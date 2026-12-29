package com.marketplace.media;

import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.ServiceUnavailableException;
import com.marketplace.shared.api.UserLookupPort;
import com.marketplace.shared.api.UserSummary;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * W1 (§4.4): the upload rules both media services share — the storage
 * gate, the content-type allowlist normalization, the size bound and the
 * server-generated object key. Extracted from {@code MediaService} when
 * the review-media path arrived: the two flows are the SAME contract
 * ({@code MEDIA_MAX_UPLOAD_BYTES}, the allowed-type list, the
 * {@code {prefix}/{ownerId}/{uuid}.{ext}} key shape) and a second copy
 * would let one side drift silently from the other.
 */
final class MediaUploadRules {

    /** Server-controlled extension mapping — the client never touches the key. */
    private static final Map<String, String> EXTENSION_BY_TYPE = Map.of(
            "image/jpeg", "jpg",
            "image/png", "png",
            "image/webp", "webp",
            "image/gif", "gif"
    );

    /**
     * G3 review round (the erasure-race findings, 2026-11-12 review): the
     * account-status gate BOTH upload services run AFTER acquiring the
     * account-media advisory lock and BEFORE any media row is saved or any
     * PUT URL is signed. The check closes the erasure race the findings
     * measured: a PENDING media row created for an account the erasure
     * snapshot already committed carries keys the purge batch never saw,
     * so its objects survive the erasure as orphans — the upload must be
     * refused instead, for the owner AND for a moderator (the admin pass in
     * the ownership verification must never bypass the owner's account
     * status).
     *
     * <p>The status source is the identity module's own seam
     * ({@code UserLookupPort} — the cross-module summary the reviews
     * module's reviewer identity already reads): {@code pseudonymizedAt}
     * null means a live account; an absent row is an account that no longer
     * exists and fails closed the same way. The rejection is the house 409
     * state-conflict — the target itself remains visible (its author's
     * erasure is what forbids NEW media), so the honest 404 negative would
     * deny a listing that is still readable (the owner-gate choice the
     * review's own wording left open: 404 or 409 — 409 is the truthful
     * state answer here).</p>
     */
    static void requireActiveAccount(UserLookupPort userLookupPort, UUID accountId) {
        UserSummary account = userLookupPort.findById(accountId).orElse(null);
        if (account == null || account.pseudonymizedAt() != null) {
            throw new ConflictException(
                    "Media uploads require an active author account — the account behind this "
                    + "target was erased (its erasure purge cannot see media created now)");
        }
    }

    private MediaUploadRules() {
    }

    /** The provider gate: absent storage (empty MEDIA_S3_* placeholders) answers the honest 503. */
    static S3MediaStorage requireStorage(ObjectProvider<S3MediaStorage> storage) {
        S3MediaStorage s3 = storage.getIfAvailable();
        if (s3 == null) {
            throw new ServiceUnavailableException(
                    "Media storage is not configured. Set MEDIA_S3_ENDPOINT, MEDIA_S3_BUCKET, "
                            + "MEDIA_S3_ACCESS_KEY and MEDIA_S3_SECRET_KEY to enable media.");
        }
        return s3;
    }

    static String normalizeContentType(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            throw new BadRequestException("Content type is required");
        }
        return contentType.trim().toLowerCase(Locale.ROOT);
    }

    static void validateContentType(MediaProperties properties, String normalizedType) {
        if (!properties.limits().allowedContentTypes().contains(normalizedType)) {
            throw new BadRequestException(
                    "Unsupported media content type: " + normalizedType
                            + " (allowed: " + properties.limits().allowedContentTypes() + ")");
        }
    }

    static void validateSize(MediaProperties properties, long sizeBytes) {
        if (sizeBytes <= 0 || sizeBytes > properties.limits().maxUploadBytes()) {
            throw new BadRequestException(
                    "Media size " + sizeBytes + " bytes is outside the allowed range (max "
                            + properties.limits().maxUploadBytes() + ")");
        }
    }

    static String buildObjectKey(String prefix, UUID ownerId, String contentType) {
        String extension = EXTENSION_BY_TYPE.getOrDefault(contentType, "bin");
        return prefix + "/" + ownerId + "/" + UUID.randomUUID() + "." + extension;
    }
}
