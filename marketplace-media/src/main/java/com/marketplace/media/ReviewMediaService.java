package com.marketplace.media;

import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.api.ReviewLookupPort;
import com.marketplace.shared.security.CurrentUserProvider;
import com.marketplace.shared.api.UserLookupPort;
import io.micrometer.observation.annotation.Observed;
import io.swagger.v3.oas.annotations.media.Schema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

/**
 * W1 (yelp-level plan §4.4 — ارتباط وسائط المراجعة): review-photo business
 * logic — the {@code MediaService} contract scoped to a review instead of
 * a listing: presigned upload bound to a server-generated key, HeadObject
 * verification at confirm, presigned reads, soft delete with the
 * after-commit storage cleanup. {@code MediaAsset.listing_id} is NOT NULL
 * by design and the organic review has no listing at all (G5), so the
 * review carries its own table and path.
 *
 * <p><b>Ownership through the reviews port (the module law):</b> the
 * review's author ({@code ReviewLookupPort.findAuthorId} — the A1
 * users.id space) owns its media; admin passes. The PUBLIC read follows
 * the review's own visibility contract: a PUBLISHED review's photos are
 * public, any other moderation state is the author's (or an admin's)
 * view only — everyone else answers the honest 404.
 */
@Service
@Transactional
public class ReviewMediaService {

    private static final Logger log = LoggerFactory.getLogger(ReviewMediaService.class);

    /** The object-key prefix of this surface — its own namespace by construction. */
    private static final String OBJECT_KEY_PREFIX = "review-media";

    private final ReviewMediaRepository reviewMediaRepository;
    private final ObjectProvider<S3MediaStorage> storage;
    private final MediaProperties properties;
    private final ReviewLookupPort reviewLookupPort;
    private final CurrentUserProvider currentUserProvider;
    private final UserLookupPort userLookupPort;
    private final java.util.concurrent.Executor mediaStorageCleanupExecutor;

    public ReviewMediaService(ReviewMediaRepository reviewMediaRepository,
                              ObjectProvider<S3MediaStorage> storage,
                              MediaProperties properties,
                              ReviewLookupPort reviewLookupPort,
                              CurrentUserProvider currentUserProvider,
                              @org.springframework.beans.factory.annotation.Qualifier(
                                      "mediaStorageCleanupExecutor")
                              java.util.concurrent.Executor mediaStorageCleanupExecutor,
                              UserLookupPort userLookupPort) {
        this.reviewMediaRepository = reviewMediaRepository;
        this.storage = storage;
        this.properties = properties;
        this.reviewLookupPort = reviewLookupPort;
        this.currentUserProvider = currentUserProvider;
        this.userLookupPort = userLookupPort;
        this.mediaStorageCleanupExecutor = mediaStorageCleanupExecutor;
    }

    /**
     * Issues a presigned PUT URL for a new asset of the given review.
     * Validates type and size BEFORE anything is signed, resolves the
     * review's author through the reviews port (the honest 404 for an
     * unknown review) and verifies the caller owns it.
     */
    @Observed(name = "media.review.upload.request")
    @PreAuthorize("isAuthenticated()")
    public ReviewMediaUploadView requestUpload(UUID reviewId, String contentType,
                                               long sizeBytes, Authentication authentication) {
        S3MediaStorage s3 = MediaUploadRules.requireStorage(storage);
        String normalizedType = MediaUploadRules.normalizeContentType(contentType);
        MediaUploadRules.validateContentType(properties, normalizedType);
        MediaUploadRules.validateSize(properties, sizeBytes);

        UUID authorId = reviewLookupPort.findAuthorId(reviewId)
                .orElseThrow(() -> new ResourceNotFoundException("Review not found: " + reviewId));
        // Re-resolve the caller's identity only after acquiring the same
        // account lock as erasure; a pre-erasure JWT check must not authorize
        // a write queued behind the committed erasure event.
        reviewMediaRepository.lockAccountMediaMutation(authorId.toString());
        verifyReviewOwnership(authorId, authentication);
        // G3 review round (the erasure-race finding on the review flow):
        // the AUTHOR's account status is checked after the lock and before
        // any row or URL — a review whose author account was erased must not
        // accept NEW media (its keys would escape the erasure snapshot as
        // orphans), including for a moderator: the admin pass in the
        // ownership verification above never bypasses the account gate, and
        // a stolen-but-unexpired author token meets the same refusal here.
        MediaUploadRules.requireActiveAccount(userLookupPort, authorId);

        // Position allocation must serialize per review (the MediaAsset
        // #241 shape — the same advisory transaction lock).
        reviewMediaRepository.lockPositionAllocation(reviewId.toString());

        // W1 §4.5 posture (CodeRabbit W1 r4, adopted from the root): the
        // anti-abuse gates do not stop at creation — the upload channel is
        // part of the same surface. The count check runs while the advisory
        // lock is held, so the limit holds under concurrent requests too.
        // PENDING uploads count (they occupy positions until cleaned), so an
        // abandoned upload still consumes one of the review's slots.
        long attached = reviewMediaRepository.countByReviewId(reviewId);
        if (attached >= properties.limits().maxAssetsPerReview()) {
            throw new BadRequestException(
                    "A review carries at most " + properties.limits().maxAssetsPerReview()
                            + " photos (including pending uploads)");
        }

        String objectKey = MediaUploadRules.buildObjectKey(OBJECT_KEY_PREFIX, reviewId, normalizedType);
        String uploadObjectKey = buildUploadStagingKey();
        ReviewMedia asset = reviewMediaRepository.save(ReviewMedia.create(
                reviewId, authorId, objectKey, uploadObjectKey, normalizedType,
                // The highest allocated position — deleted rows included — plus
                // one: never re-issue a position a remaining row already holds
                // (greptile W1 r10).
                sizeBytes, reviewMediaRepository.findMaxPositionByReviewId(reviewId) + 1));

        // F-004 unioned with G3's staging design — the review channel's twin:
        // the declared size rides the signature on the staging key (the
        // storage itself refuses a PUT of any other length).
        String uploadUrl = s3.presignUpload(uploadObjectKey, normalizedType, sizeBytes);
        return new ReviewMediaUploadView(asset.getId(), uploadObjectKey, uploadUrl, properties.limits().presignTtl());
    }

    /**
     * The review's author must be the caller (admin passes) — the
     * {@code MediaService.verifyOwnership} shape, with the review's author
     * as the ownership fact (there is no provider profile between the
     * caller and the asset here).
     */
    private void verifyReviewOwnership(UUID authorId, Authentication authentication) {
        UUID currentUserId = currentUserProvider.getCurrentUserId(authentication);
        if (currentUserProvider.isAdmin(authentication)) {
            return;
        }
        if (!authorId.equals(currentUserId)) {
            throw new AccessDeniedException("You do not own this review's media");
        }
    }

    private String buildUploadStagingKey() {
        return "media-upload-staging/" + UUID.randomUUID();
    }

    private void verifyAssetOwnership(ReviewMedia asset, Authentication authentication) {
        verifyReviewOwnership(asset.getUploaderId(), authentication);
    }

    @Transactional(readOnly = true)
    public ReviewMedia getById(UUID id) {
        return reviewMediaRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Review media not found: " + id));
    }

    /**
     * Confirms an upload: verifies via HeadObject that the object exists
     * with exactly the declared type and size, then moves the asset to
     * UPLOADED. No thumbnail pipeline here (that pipeline is
     * MediaAsset-scoped by contract) — the original object is what the
     * read path serves.
     */
    @Observed(name = "media.review.upload.confirm")
    @PreAuthorize("isAuthenticated()")
    public ReviewMediaView confirmUpload(UUID mediaId, Authentication authentication) {
        S3MediaStorage s3 = MediaUploadRules.requireStorage(storage);
        ReviewMedia asset = reviewMediaRepository.findByIdForUpdate(mediaId)
                .orElseThrow(() -> new ResourceNotFoundException("Review media not found: " + mediaId));
        verifyAssetOwnership(asset, authentication);
        if (asset.getStatus() != MediaAssetStatus.PENDING_UPLOAD) {
            if (asset.getStatus() == MediaAssetStatus.UPLOADED) {
                // F5 (CodeRabbit full review 2026-11-28): the review-media twin
                // of MediaService's idempotent confirm — an already-confirmed
                // upload re-answers the same view, never a 409 for a state it
                // already achieved; PURGE_PENDING/PURGED keep the honest 409.
                return toView(asset, s3.presignDownload(asset.getObjectKey()));
            }
            throw new ConflictException("Review media upload is not pending confirmation: " + mediaId);
        }

        String uploadObjectKey = asset.getUploadObjectKey() == null
                ? asset.getObjectKey() : asset.getUploadObjectKey();
        boolean promotedFromStaging = !uploadObjectKey.equals(asset.getObjectKey());
        if (promotedFromStaging) {
            // F3 (CodeRabbit full review 2026-11-28): the staging path's atomic
            // conditional copy (copyVerifiedObject's HEAD + size/type/etag checks
            // + copySourceIfMatch) IS the verification — the pre-fix outer
            // verifyUploaded HEAD was a redundant round trip whose generic 400
            // could mask the copy's own more precise answers.
            s3.copyVerifiedObject(uploadObjectKey, asset.getObjectKey(),
                    asset.getContentType(), asset.getSizeBytes());
        } else {
            // F3's kept half: the direct path (legacy rows whose upload key IS
            // the final key) has nothing to promote — verifyUploaded remains
            // its anti-forgery gate.
            boolean verified = s3.verifyUploaded(uploadObjectKey, asset.getContentType(), asset.getSizeBytes());
            if (!verified) {
                throw new BadRequestException(
                        "Object not found in storage (or type/size mismatch) for media: " + mediaId);
            }
        }
        asset.markUploaded();
        if (promotedFromStaging) {
            deleteStagingObjectAfterCommit(s3, uploadObjectKey);
        }
        return toView(asset, s3.presignDownload(asset.getObjectKey()));
    }

    private void deleteStagingObjectAfterCommit(S3MediaStorage s3, String stagingKey) {
        Runnable cleanup = () -> {
            try {
                s3.deleteObjects(List.of(stagingKey));
            } catch (RuntimeException ex) {
                log.warn("Review staging cleanup failed for key {} (bucket lifecycle will own it): {}",
                        stagingKey, ex.getMessage());
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    // Round 11 (the IikH finding): the twin of MediaService's
                    // staging cleanup — the background executor, not the
                    // confirmation's response thread.
                    // Round 12 (the Ly-G finding): a REJECTED submit must never
                    // propagate to the caller (the review row is already
                    // UPLOADED); the lifecycle rule owns the orphan.
                    try {
                        mediaStorageCleanupExecutor.execute(cleanup);
                    } catch (java.util.concurrent.RejectedExecutionException rejected) {
                        log.warn("Review staging cleanup was not accepted by the background executor"
                                + " (key {} — the bucket lifecycle rule owns it): {}",
                                stagingKey, rejected.toString());
                    }
                }
            });
        } else {
            cleanup.run();
        }
    }

    /**
     * The read path: presigned GET URLs for every UPLOADED asset of the
     * review, in display order. Visibility follows the review's own
     * contract — PUBLISHED is public; any other moderation state is the
     * author's (or an admin's) view, everyone else answers the honest 404
     * (a non-published review never leaks its existence through its media
     * either).
     */
    @Transactional(readOnly = true)
    public List<ReviewMediaView> listByReview(UUID reviewId, Authentication authentication) {
        S3MediaStorage s3 = MediaUploadRules.requireStorage(storage);
        if (reviewLookupPort.findVisibleAuthorId(reviewId).isEmpty()) {
            UUID authorId = reviewLookupPort.findAuthorId(reviewId)
                    .orElseThrow(() -> new ResourceNotFoundException("Review not found: " + reviewId));
            boolean admin = authentication != null && currentUserProvider.isAdmin(authentication);
            UUID caller = authentication == null
                    ? null
                    : currentUserProvider.tryGetCurrentUserId(authentication).orElse(null);
            if (!admin && !authorId.equals(caller)) {
                throw new ResourceNotFoundException("Review not found: " + reviewId);
            }
        }
        return reviewMediaRepository
                .findByReviewIdAndStatusOrderByPositionAsc(reviewId, MediaAssetStatus.UPLOADED)
                .stream()
                .map(asset -> toView(asset, s3.presignDownload(asset.getObjectKey())))
                .toList();
    }

    /**
     * Soft-deletes the asset and removes the storage object best-effort
     * AFTER the commit (the MediaService delete contract verbatim).
     */
    @Observed(name = "media.review.asset.delete")
    @PreAuthorize("isAuthenticated()")
    public void delete(UUID mediaId, Authentication authentication) {
        S3MediaStorage s3 = MediaUploadRules.requireStorage(storage);
        ReviewMedia asset = getById(mediaId);
        verifyAssetOwnership(asset, authentication);

        reviewMediaRepository.delete(asset);
        String objectKey = asset.getObjectKey();
        String uploadKey = asset.getUploadObjectKey();
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    removeStorageObjects(s3, objectKey, uploadKey);
                }
            });
        } else {
            // No active transaction (unit tests) — remove immediately.
            removeStorageObjects(s3, objectKey, uploadKey);
        }
    }

    private ReviewMediaView toView(ReviewMedia asset, String downloadUrl) {
        return new ReviewMediaView(
                asset.getId(),
                asset.getReviewId(),
                asset.getContentType(),
                asset.getSizeBytes(),
                asset.getStatus().name(),
                asset.getPosition(),
                downloadUrl,
                asset.getCreatedAt());
    }

    /**
     * Storage-side removal failure is logged, never fatal — bucket
     * lifecycle rules own orphans (the MediaService D3 contract).
     */
    private void removeStorageObjects(S3MediaStorage s3, String objectKey, String uploadKey) {
        removeStorageObject(s3, objectKey);
        if (uploadKey != null && !uploadKey.equals(objectKey)) {
            removeStorageObject(s3, uploadKey);
        }
    }

    private void removeStorageObject(S3MediaStorage s3, String objectKey) {
        try {
            s3.deleteObject(objectKey);
        } catch (RuntimeException ex) {
            log.warn("Storage object removal failed for key {} (bucket lifecycle will own it): {}",
                    objectKey, ex.getMessage());
        }
    }

    /** Upload request carrier — the client PUTs its bytes to {@code uploadUrl}, then calls confirm. */
    @Schema(description = "Presigned review-media upload response")
    public record ReviewMediaUploadView(
            @Schema(description = "The persisted review-media asset id",
                    example = "f47ac10b-58cc-4372-a567-0e02b2c3d479")
            UUID mediaId,
            @Schema(description = "Temporary server-generated staging key accepted only by the presigned PUT",
                    example = "media-upload-staging/1b2c3d4e-....")
            String objectKey,
            @Schema(description = "Presigned PUT URL (the TTL is urlLifetime)")
            String uploadUrl,
            @Schema(description = "How long the presigned URL stays valid", example = "PT15M")
            Duration urlLifetime) {
    }

    /** Read/confirm response — the presigned GET URL is freshly signed per call. */
    @Schema(description = "Review media asset with a presigned read link")
    public record ReviewMediaView(
            @Schema(description = "The review-media asset id",
                    example = "f47ac10b-58cc-4372-a567-0e02b2c3d479")
            UUID id,
            @Schema(description = "The review this asset belongs to")
            UUID reviewId,
            @Schema(description = "Image content type", example = "image/jpeg")
            String contentType,
            @Schema(description = "Object size in bytes", example = "418381")
            long sizeBytes,
            @Schema(description = "Asset lifecycle status", example = "UPLOADED")
            String status,
            @Schema(description = "Display order within the review (1-based)", example = "1")
            int position,
            @Schema(description = "Presigned GET URL of the original object")
            String downloadUrl,
            @Schema(description = "Creation timestamp", example = "2026-10-01T12:00:00Z")
            java.time.Instant createdAt) {
    }
}
