package com.marketplace.media;

import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.ListingPublicStatePort;
import com.marketplace.shared.api.PostLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ProviderSummary;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.api.ServiceUnavailableException;
import com.marketplace.shared.security.CurrentUserProvider;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class MediaServiceTest {

    @Mock
    private MediaAssetRepository repository;
    @Mock
    private ObjectProvider<S3MediaStorage> storageProvider;
    @Mock
    private S3MediaStorage storage;
    @Mock
    private ListingPriceProvider listingPriceProvider;
    @Mock
    private ListingPublicStatePort listingPublicStatePort;
    @Mock
    private ProviderLookupPort providerLookupPort;
    @Mock
    private PostLookupPort postLookupPort;
    @Mock
    private com.marketplace.shared.api.ProductLookupPort productLookupPort;
    @Mock
    private CurrentUserProvider currentUserProvider;
    private final com.marketplace.shared.api.UserLookupPort userLookupPort = mock(com.marketplace.shared.api.UserLookupPort.class);
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    @Mock
    private Authentication authentication;

    private MediaService service;
    private final UUID userId = UUID.randomUUID();
    private final UUID providerId = UUID.randomUUID();
    private final UUID listingId = UUID.randomUUID();

    /**
     * D3: a real registry so the thumbnail failure counter's increments are
     * assertable in these unit tests — the same contract the integration
     * test pins against the module slice.
     */
    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    @BeforeEach
    void setUp() {
        service = new MediaService(repository, storageProvider, mediaProperties(),
                listingPriceProvider, listingPublicStatePort, providerLookupPort, postLookupPort,
                productLookupPort, currentUserProvider, eventPublisher, new MediaThumbnailMetrics(meterRegistry),
                // Round 11 (IikH): the unit tests' cleanup stays synchronous
                // (the no-transaction path runs the task inline anyway).
                Runnable::run, userLookupPort);
        // G3 review round: the erasure gate's default — a live account
        // (pseudonymizedAt = null). Tests asserting the refusal override it.
        org.mockito.Mockito.lenient()
                .when(userLookupPort.findById(org.mockito.ArgumentMatchers.any(UUID.class)))
                .thenAnswer(inv -> java.util.Optional.of(new com.marketplace.shared.api.UserSummary(
                        inv.getArgument(0), "owner@example.com", "Owner", "USER",
                        java.time.Instant.EPOCH, java.time.Instant.EPOCH, null)));
        // R5 default: the listing is on the public surface — every test that
        // does not stub the publication state explicitly reads the public
        // path (the pre-fix behavior's surface).
        lenient().when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(true);
    }

    /**
     * Builds the media properties stub (bucket, allowed types, size limit)
     * shared by the tests in this class.
     */
    private MediaProperties mediaProperties() {
        return new MediaProperties(
                new MediaProperties.Storage("", "auto", "", "", "", false),
                new MediaProperties.Limits(10_485_760L, 10,
                        Set.of("image/jpeg", "image/png", "image/webp", "image/gif"),
                        Duration.ofMinutes(15), 640, 25_000_000L));
    }

    /**
     * Stubs the happy-path ownership: the user-owned profile
     * ({@code findByUserId}, A1) matches the asset's provider.
     */
    private void mockOwner() {
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", userId)));
    }

    private MediaAsset pendingAsset() {
        return MediaAsset.create(listingId, providerId, "listings/" + listingId + "/" + UUID.randomUUID() + ".jpg",
                "image/jpeg", 2048L, 1);
    }

    // ---------- L48: the post target (gap #2 — post images) ----------

    private final UUID postId = UUID.randomUUID();

    /** L48: the author stub — the post flow's ownership is a direct user-id compare. */
    private void mockAuthor() {
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, true));
    }

    private MediaAsset pendingPostAsset() {
        return MediaAsset.createForPost(postId, userId,
                "posts/" + postId + "/" + UUID.randomUUID() + ".jpg", "image/jpeg", 2048L, 1);
    }

    /**
     * L48: the post flow issues a presigned PUT under the posts/ namespace,
     * position-allocated per post — the listing flow's contract verbatim on
     * the second target.
     */
    @Test
    void requestPostUpload_byAuthor_returnsPresignedViewUnderPostsNamespace() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        mockAuthor();
        // Greptile W1 r10 (adopted): allocation reads the max, not the count —
        // the unstubbed findMaxPositionByPostId mock answers 0, so the first
        // upload still takes position 1 without a stale count stub.
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(storage.presignUpload(any(), eq("image/jpeg"), anyLong()))
                .thenReturn("https://storage.example/signed-put");

        var view = service.requestPostUpload(postId, "image/jpeg", 2048L, authentication);

        assertEquals("https://storage.example/signed-put", view.uploadUrl());
        assertEquals(Duration.ofMinutes(15), view.urlLifetime());
        assertTrue(view.objectKey().startsWith("media-upload-staging/"));
        var saved = org.mockito.ArgumentCaptor.forClass(MediaAsset.class);
        verify(repository).save(saved.capture());
        assertTrue(saved.getValue().getObjectKey().startsWith("posts/" + postId + "/"));
        assertEquals(view.objectKey(), saved.getValue().getUploadObjectKey());
        verify(repository).lockPostPositionAllocation(postId.toString());
        // F-004 unioned with G3's staging design: the declared size rides the
        // signature — the verify carries it on the staging key.
        verify(storage).presignUpload(view.objectKey(), "image/jpeg", 2048L);
        var authorizationOrder = org.mockito.Mockito.inOrder(repository, currentUserProvider);
        authorizationOrder.verify(repository).lockAccountMediaMutation(userId.toString());
        authorizationOrder.verify(currentUserProvider).getCurrentUserId(authentication);
    }

    /** L48: an unknown/hidden/deleted post answers the port's honest 404. */
    @Test
    void requestPostUpload_forUnknownPost_throwsNotFound() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(postLookupPort.getPostInfo(postId))
                .thenThrow(new ResourceNotFoundException("Post", postId));

        assertThrows(ResourceNotFoundException.class,
                () -> service.requestPostUpload(postId, "image/jpeg", 1024L, authentication));
        verify(repository, never()).save(any());
    }

    /**
     * L48: the author gate — a member who is NOT the post's author is
     * denied, even though the member domain needs no PROVIDER role (the
     * direct user-id compare; no provider-profile resolution involved).
     */
    @Test
    void requestPostUpload_byNonAuthor_isDenied() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, UUID.randomUUID(), true));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);

        assertThrows(AccessDeniedException.class,
                () -> service.requestPostUpload(postId, "image/jpeg", 1024L, authentication));
        verify(repository, never()).save(any());
    }

    /**
     * The #484 review round: the community-write gate rides the post
     * target's request path — a REJECTED membership (or an absent one)
     * answers the same 403 the post service's own publish/comment/react
     * commands answer, BEFORE anything is signed or persisted.
     */
    @Test
    void requestPostUpload_byRejectedAuthor_isDeniedBeforeAnyWrite() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, false));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);

        assertThrows(AccessDeniedException.class,
                () -> service.requestPostUpload(postId, "image/jpeg", 1024L, authentication));
        verify(repository, never()).save(any());
        verify(storage, never()).presignUpload(any(), any(), anyLong());
    }

    /**
     * R-9 (CodeRabbit round 8, 2026-12-01T06:14:18Z — the fifth finding):
     * the write right is membership-derived state — the request re-reads it
     * AFTER the owner fence, so a membership revoked while this request
     * waited for the lock answers the 403 on the FRESH read (the pre-fix
     * code verified only the pre-lock snapshot and issued a usable upload
     * link to an already-rejected member).
     */
    @Test
    void requestPostUpload_staleWriteRightSnapshot_reReadUnderFence_rejects() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        // First read (pre-lock): still writable. Second read (post-lock,
        // this request's own re-read): the membership was revoked while the
        // request waited for the fence.
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, true))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, false));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);

        assertThrows(AccessDeniedException.class,
                () -> service.requestPostUpload(postId, "image/jpeg", 1024L, authentication));
        verify(repository, never()).save(any());
        verify(storage, never()).presignUpload(any(), any(), anyLong());
        // The re-read is real: the port was consulted twice (snapshot + fence).
        verify(postLookupPort, org.mockito.Mockito.times(2)).getPostInfo(postId);
    }

    /**
     * L48: the confirm gate became target-aware — a POST asset's author
     * (a plain member, no provider profile) confirms via the DIRECT
     * user-id compare; the provider-profile resolution would 403 a
     * member who owns nothing in the provider domain.
     */
    @Test
    void confirmUpload_postAsset_byAuthor_directUserCompare() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingPostAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        // The #484 review round: the confirm path re-resolves the post fresh
        // — the author's write right and the post's visibility both hold
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, true));
        when(storage.verifyUploaded(asset.getObjectKey(), "image/jpeg", 2048L)).thenReturn(true);

        var view = service.confirmUpload(asset.getId(), authentication);

        assertEquals(MediaAssetStatus.UPLOADED, asset.getStatus());
        assertEquals(postId, view.postId());
        assertNull(view.listingId());
        verify(providerLookupPort, never()).findByUserId(any());
        verify(eventPublisher).publishEvent(any(com.marketplace.shared.api.MediaUploadedEvent.class));
    }

    /**
     * The #484 review round's measured window, closed: a presigned URL
     * issued while the author was writable must NOT confirm after the
     * membership's rejection — the re-resolution refuses with the same
     * 403, and the asset stays PENDING (never UPLOADED, never served).
     */
    @Test
    void confirmUpload_postAsset_whenAuthorRejected_refusesAndStaysPending() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingPostAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(postLookupPort.getPostInfo(postId))
                .thenReturn(new PostLookupPort.PostInfo(postId, userId, false));

        assertThrows(AccessDeniedException.class,
                () -> service.confirmUpload(asset.getId(), authentication));

        assertEquals(MediaAssetStatus.PENDING_UPLOAD, asset.getStatus());
        verify(storage, never()).verifyUploaded(any(), any(), org.mockito.ArgumentMatchers.anyLong());
        verify(eventPublisher, never()).publishEvent(any());
    }

    /**
     * The confirm re-resolution honors the seam's own VISIBLE-only
     * contract: a post moderated-hidden between request and confirm
     * answers the honest 404 (attaching to the dead is nonsense), and
     * the asset stays PENDING.
     */
    @Test
    void confirmUpload_postAsset_whenPostHidden_answersTheHonest404() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingPostAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(postLookupPort.getPostInfo(postId))
                .thenThrow(new ResourceNotFoundException("Post", postId));

        assertThrows(ResourceNotFoundException.class,
                () -> service.confirmUpload(asset.getId(), authentication));

        assertEquals(MediaAssetStatus.PENDING_UPLOAD, asset.getStatus());
        verify(eventPublisher, never()).publishEvent(any());
    }

    /**
     * L48: the admin pass survives on the POST target for the moderation
     * surface (confirm/delete) — mirroring the listing flow's ownership
     * rule one level down.
     */
    @Test
    void confirmUpload_postAsset_byAdmin_passesForModeration() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingPostAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);
        when(storage.verifyUploaded(asset.getObjectKey(), "image/jpeg", 2048L)).thenReturn(true);

        service.confirmUpload(asset.getId(), authentication);

        assertEquals(MediaAssetStatus.UPLOADED, asset.getStatus());
    }

    /**
     * L48: the feed's grouped read — UPLOADED-only, presigned original +
     * thumb, (postId, position) order preserved; the empty page costs
     * nothing.
     */
    @Test
    void listByPostIds_onlyUploadedPresigned_andEmptyShortCircuits() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);

        assertEquals(List.of(), service.listByPostIds(List.of()));
        assertEquals(List.of(), service.listByPostIds(null));

        MediaAsset uploaded = pendingPostAsset();
        uploaded.markUploaded();
        when(repository.findByPostIdInAndStatusOrderByPostIdAscPositionAsc(
                java.util.List.of(postId), MediaAssetStatus.UPLOADED))
                .thenReturn(java.util.List.of(uploaded));
        when(storage.presignDownload(uploaded.getObjectKey())).thenReturn("https://storage.example/get");

        var entries = service.listByPostIds(java.util.List.of(postId));

        assertEquals(1, entries.size());
        assertEquals(postId, entries.get(0).postId());
        assertEquals(uploaded.getId(), entries.get(0).mediaId());
        assertEquals("https://storage.example/get", entries.get(0).url());
        assertNull(entries.get(0).thumbUrl());
        assertEquals("image/jpeg", entries.get(0).contentType());
        assertEquals(1, entries.get(0).position());
        // the PENDING row never rode the read
        verify(repository).findByPostIdInAndStatusOrderByPostIdAscPositionAsc(
                java.util.List.of(postId), MediaAssetStatus.UPLOADED);
    }

    /**
     * The 2026-10-01 CI round's measured fix, pinned: a feed page whose
     * posts carry NO photos never requires the storage channel — the
     * text feed survives an unconfigured storage (the honest degradation)
     * instead of the whole surface failing with the 503 that killed three
     * NeighborhoodPostModuleIntegrationTest criteria and two
     * ContentReportModuleIntegrationTest criteria. The unstubbed
     * ObjectProvider mock answers null (the unconfigured channel) without
     * a stubbing — the reordered read never even asks.
     */
    @Test
    void listByPostIds_noRowsAndNoStorage_answersTheHonestEmptyList() {
        when(repository.findByPostIdInAndStatusOrderByPostIdAscPositionAsc(
                java.util.List.of(postId), MediaAssetStatus.UPLOADED))
                .thenReturn(java.util.List.of());

        assertEquals(List.of(), service.listByPostIds(java.util.List.of(postId)));
    }

    /**
     * The mirror for the listing gallery: a photo-less listing's read
     * survives an unconfigured storage channel the same way (no stub —
     * the reordered read never asks the provider; the R5 gate rides the
     * setUp's public-path default for the shared listingId).
     */
    @Test
    void listByListing_noRowsAndNoStorage_answersTheHonestEmptyList() {
        when(repository.findByListingIdAndStatusOrderByPositionAsc(listingId, MediaAssetStatus.UPLOADED))
                .thenReturn(java.util.List.of());

        assertEquals(List.of(), service.listByListing(listingId, authentication));
    }

    @Test
    void requestUpload_withoutStorageConfigured_answers503() {
        when(storageProvider.getIfAvailable()).thenReturn(null);

        ServiceUnavailableException ex = assertThrows(ServiceUnavailableException.class,
                () -> service.requestUpload(listingId, "image/jpeg", 1024L, authentication));
        assertEquals(503, ex.getStatusCode().value());
    }

    @Test
    void requestUpload_withUnsupportedContentType_rejectsBeforeSigning() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);

        assertThrows(BadRequestException.class,
                () -> service.requestUpload(listingId, "video/mp4", 1024L, authentication));
        verify(storage, never()).presignUpload(any(), any(), anyLong());
    }

    /**
     * An oversize upload is rejected before any presign request is made —
     * validation precedes the storage side effect.
     */
    @Test
    void requestUpload_withOversize_rejectsBeforeSigning() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);

        assertThrows(BadRequestException.class,
                () -> service.requestUpload(listingId, "image/jpeg", 10_485_761L, authentication));
        verify(storage, never()).presignUpload(any(), any(), anyLong());
    }

    /**
     * A provider id owned by another user is denied at upload request
     * time (A1 lookup).
     */
    @Test
    void requestUpload_byNonOwner_isDenied() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", UUID.randomUUID())));

        assertThrows(AccessDeniedException.class,
                () -> service.requestUpload(listingId, "image/jpeg", 1024L, authentication));
        verify(repository, never()).save(any());
    }

    @Test
    void requestUpload_byOwner_returnsPresignedView() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        mockOwner();
        // Greptile W1 r10 (adopted): max-based allocation — same as the post
        // twin above, no stale count stub.
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(storage.presignUpload(any(), eq("image/jpeg"), anyLong()))
                .thenReturn("https://storage.example/signed-put");

        var view = service.requestUpload(listingId, "IMAGE/JPEG", 2048L, authentication);

        assertEquals("https://storage.example/signed-put", view.uploadUrl());
        assertEquals(Duration.ofMinutes(15), view.urlLifetime());
        // The signed destination is temporary; the published key stays on the
        // persisted asset and cannot be recreated through the old PUT URL.
        assertTrue(view.objectKey().startsWith("media-upload-staging/"));
        var saved = org.mockito.ArgumentCaptor.forClass(MediaAsset.class);
        verify(repository).save(saved.capture());
        // server-generated key: listings/{listingId}/{uuid}.jpg — extension from the normalized type
        assertTrue(saved.getValue().getObjectKey().startsWith("listings/" + listingId + "/"));
        assertEquals("jpg", saved.getValue().getObjectKey().split("/")[2].split("\\.")[1]);
        assertEquals(view.objectKey(), saved.getValue().getUploadObjectKey());
        // F-004 unioned with G3's staging design: the declared size rides the
        // signature — the verify carries it on the staging key.
        verify(storage).presignUpload(view.objectKey(), "image/jpeg", 2048L);
        var authorizationOrder = org.mockito.Mockito.inOrder(repository, currentUserProvider);
        authorizationOrder.verify(repository).lockAccountMediaMutation(providerId.toString());
        authorizationOrder.verify(currentUserProvider).getCurrentUserId(authentication);
    }

    @Test
    void requestUpload_refusesAnErasedProviderAccount_afterTheLock() {
        // G3 review round (the erasure-race finding on the listing flow): the
        // OWNER's account status is checked after the lock and before any row
        // or URL — a listing whose provider account was erased must not
        // accept NEW media (its keys would escape the erasure snapshot as
        // orphans), including for a moderator: the admin pass in the ownership
        // verification never bypasses the account gate.
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        // The admin half: getCurrentUserId is consumed by the ownership
        // prelude, but the admin pass returns before findByUserId — the
        // full mockOwner() would leave that stub unconsumed under strict
        // stubs, so stub exactly what this path reads.
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true); // the admin half
        when(userLookupPort.findById(providerId)).thenReturn(java.util.Optional.of(
                new com.marketplace.shared.api.UserSummary(providerId, "e@e.test", "Erased",
                        "USER", java.time.Instant.EPOCH, java.time.Instant.EPOCH,
                        java.time.Instant.EPOCH)));

        com.marketplace.shared.api.ConflictException thrown =
                assertThrows(com.marketplace.shared.api.ConflictException.class,
                        () -> service.requestUpload(listingId, "image/jpeg", 2048L, authentication));

        assertTrue(thrown.getMessage().contains("erased"));
        verify(repository).lockAccountMediaMutation(providerId.toString());
        verify(repository, never()).save(any(MediaAsset.class));
        verify(storage, never()).presignUpload(any(), any(), anyLong());
    }

    @Test
    void requestUpload_byOwner_returnsPresignedView_whenTheAccountIsLive() {
        // The gate's active half: a LIVE account (pseudonymizedAt = null —
        // the default stub) keeps the upload path exactly as before.
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        mockOwner();
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(storage.presignUpload(any(), eq("image/jpeg"), anyLong()))
                .thenReturn("https://storage.example/signed-put");

        var view = service.requestUpload(listingId, "image/jpeg", 2048L, authentication);

        assertEquals("https://storage.example/signed-put", view.uploadUrl());
        verify(userLookupPort).findById(providerId);
    }

    @Test
    void requestUpload_forMissingListing_throwsNotFound() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenThrow(new ResourceNotFoundException("Listing", listingId));

        assertThrows(ResourceNotFoundException.class,
                () -> service.requestUpload(listingId, "image/jpeg", 1024L, authentication));
    }

    @Test
    void confirmUpload_whenStorageVerifyFails_staysPending() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();
        when(storage.verifyUploaded(asset.getObjectKey(), "image/jpeg", 2048L)).thenReturn(false);

        assertThrows(BadRequestException.class,
                () -> service.confirmUpload(asset.getId(), authentication));
        assertEquals(MediaAssetStatus.PENDING_UPLOAD, asset.getStatus());
    }

    /**
     * A confirm on an asset whose storage object verified transitions the
     * asset to UPLOADED and persists it.
     */
    @Test
    void confirmUpload_whenVerified_marksUploaded() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();
        when(storage.verifyUploaded(asset.getObjectKey(), "image/jpeg", 2048L)).thenReturn(true);
        when(storage.presignDownload(asset.getObjectKey())).thenReturn("https://storage.example/signed-get");

        var view = service.confirmUpload(asset.getId(), authentication);

        assertEquals("UPLOADED", view.status());
        assertEquals("https://storage.example/signed-get", view.downloadUrl());
    }

    /**
     * A provider id owned by another user is denied at upload
     * confirmation (A1 lookup).
     */
    @Test
    void confirmUpload_promotesStagingObjectToPermanentKeyBeforePublishing() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        String finalKey = "listings/" + listingId + "/photo.jpg";
        String stagingKey = "media-upload-staging/" + UUID.randomUUID();
        MediaAsset asset = MediaAsset.create(listingId, providerId, finalKey, stagingKey,
                "image/jpeg", 2048L, 1);
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();
        // F3 (the full review 2026-11-28): the staging confirm's verification IS
        // the atomic conditional copy — no outer verifyUploaded HEAD on this
        // path (the mocked copy plays the verification role here; the module
        // test pins the call shape and the promotion-before-publishing order).
        when(storage.presignDownload(finalKey)).thenReturn("https://storage.example/signed-get");

        var view = service.confirmUpload(asset.getId(), authentication);

        assertEquals(MediaAssetStatus.UPLOADED, asset.getStatus());
        assertEquals(stagingKey, asset.getUploadObjectKey());
        assertEquals("https://storage.example/signed-get", view.downloadUrl());
        verify(storage, never()).verifyUploaded(anyString(), anyString(), any(Long.class));
        verify(storage).copyVerifiedObject(stagingKey, finalKey, "image/jpeg", 2048L);
        verify(storage).deleteObjects(List.of(stagingKey));
    }

    @Test
    void confirmUpload_defersStagingDeletionUntilAfterCommit() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        String finalKey = "listings/" + listingId + "/commit.jpg";
        String stagingKey = "media-upload-staging/" + UUID.randomUUID();
        MediaAsset asset = MediaAsset.create(listingId, providerId, finalKey, stagingKey,
                "image/jpeg", 2048L, 1);
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();
        // F3: no verifyUploaded stub on the staging path (the conditional copy
        // is the verification — a mocked no-op here); the old stub would be
        // an UnnecessaryStubbing under this class's strict Mockito.
        when(storage.presignDownload(finalKey)).thenReturn("https://storage.example/committed");

        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.confirmUpload(asset.getId(), authentication);

            // The final object exists, but the only retry source is retained
            // until the database has committed UPLOADED.
            verify(storage, never()).deleteObjects(List.of(stagingKey));
            var synchronizations = org.springframework.transaction.support.TransactionSynchronizationManager
                    .getSynchronizations();
            assertEquals(1, synchronizations.size());
            synchronizations.forEach(
                    org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            verify(storage).deleteObjects(List.of(stagingKey));
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void confirmUpload_byNonOwner_isDenied() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", UUID.randomUUID())));

        assertThrows(AccessDeniedException.class,
                () -> service.confirmUpload(asset.getId(), authentication));
        assertEquals(MediaAssetStatus.PENDING_UPLOAD, asset.getStatus());
    }

    @Test
    void confirmUpload_byAdmin_bypassesOwnership() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        lenient().when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);
        when(storage.verifyUploaded(asset.getObjectKey(), "image/jpeg", 2048L)).thenReturn(true);
        when(storage.presignDownload(asset.getObjectKey())).thenReturn("https://storage.example/signed-get");

        var view = service.confirmUpload(asset.getId(), authentication);
        assertEquals("UPLOADED", view.status());
    }

    @Test
    void listByListing_onlyReturnsUploadedPresigned() {
        // R5: an ACTIVE listing serves EVERYONE — the public read consults
        // no identity at all (the anonymous caller's shape).
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset uploaded = pendingAsset();
        uploaded.markUploaded();
        when(repository.findByListingIdAndStatusOrderByPositionAsc(listingId, MediaAssetStatus.UPLOADED))
                .thenReturn(java.util.List.of(uploaded));
        when(storage.presignDownload(uploaded.getObjectKey())).thenReturn("https://storage.example/signed-get");

        var views = service.listByListing(listingId, authentication);

        assertEquals(1, views.size());
        assertEquals("https://storage.example/signed-get", views.get(0).downloadUrl());
        verify(listingPublicStatePort).isPubliclyVisible(listingId);
        verifyNoInteractions(currentUserProvider);
    }

    // ---- R5 (comprehensive-review-ar-fix plan §4/R5 — media privacy) ----

    @Test
    void listByListing_nonPublicListing_answersThePublicSurface404ToTheAnonymousCaller() {
        // The measured defect: a PAUSED (or ARCHIVED / DRAFT) listing's
        // photos were fully readable by any anonymous caller. The gate now
        // answers the public listing surface's own 404 shape. (No storage
        // stub: the merged ordering runs the gate BEFORE requireStorage —
        // the 404 fires without ever touching the channel.)
        when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(false);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L, "SAR"));
        when(currentUserProvider.tryGetCurrentUserId(authentication)).thenReturn(Optional.empty());

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class,
                () -> service.listByListing(listingId, authentication));
        assertTrue(ex.getMessage().contains("Listing not found"));
        verify(repository, never()).findByListingIdAndStatusOrderByPositionAsc(any(), any());
    }

    @Test
    void listByListing_nonPublicListing_answers404ToTheForeignAuthenticatedCaller() {
        // Appearance consistency: the public listing surface confirms
        // nothing to non-owners — the foreign authenticated caller gets the
        // same 404, not a 403 that reveals the listing's existence. (No
        // storage stub — the gate fires before the channel in the merged
        // ordering.)
        when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(false);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L, "SAR"));
        when(currentUserProvider.tryGetCurrentUserId(authentication)).thenReturn(Optional.of(UUID.randomUUID()));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class,
                () -> service.listByListing(listingId, authentication));
        verify(repository, never()).findByListingIdAndStatusOrderByPositionAsc(any(), any());
    }

    @Test
    void listByListing_nonPublicListing_servesTheOwningProvider() {
        // The owner-viewer path: the provider keeps reading his paused/
        // draft listing's media through the same read point (the L34
        // optional-identity seam resolving his JWT).
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(false);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L, "SAR"));
        when(currentUserProvider.tryGetCurrentUserId(authentication)).thenReturn(Optional.of(userId));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", userId)));
        MediaAsset uploaded = pendingAsset();
        uploaded.markUploaded();
        when(repository.findByListingIdAndStatusOrderByPositionAsc(listingId, MediaAssetStatus.UPLOADED))
                .thenReturn(java.util.List.of(uploaded));
        when(storage.presignDownload(uploaded.getObjectKey())).thenReturn("https://storage.example/signed-get");

        var views = service.listByListing(listingId, authentication);

        assertEquals(1, views.size());
        assertEquals("https://storage.example/signed-get", views.get(0).downloadUrl());
    }

    @Test
    void listByListing_unknownListing_answersThePublicSurface404() {
        // Unknown id: not publicly visible, and the listing resolution
        // itself answers the public path's own 404 (getListingInfo routes
        // through getById). (No storage stub — the gate fires before the
        // channel in the merged ordering.)
        when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(false);
        when(listingPriceProvider.getListingInfo(listingId))
                .thenThrow(new ResourceNotFoundException("Listing", listingId));

        assertThrows(ResourceNotFoundException.class,
                () -> service.listByListing(listingId, authentication));
        verify(repository, never()).findByListingIdAndStatusOrderByPositionAsc(any(), any());
    }

    @Test
    void delete_removesRecordAndBestEffortObject() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        // Round 9 (2026-12-01): delete reads the row under the SAME pessimistic
        // lock the thumbnail worker writes under — the mock follows the read.
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();

        service.delete(asset.getId(), authentication);

        verify(repository).delete(asset);
        verify(storage).deleteObject(asset.getObjectKey());
    }

    @Test
    void delete_pendingUploadAlsoRemovesItsStagingObject() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        String finalKey = "listings/" + listingId + "/pending.jpg";
        String stagingKey = "media-upload-staging/" + UUID.randomUUID();
        MediaAsset asset = MediaAsset.create(listingId, providerId, finalKey, stagingKey,
                "image/jpeg", 1024L, 1);
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();

        service.delete(asset.getId(), authentication);

        verify(repository).delete(asset);
        verify(storage).deleteObject(finalKey);
        verify(storage).deleteObject(stagingKey);
    }

    @Test
    void delete_whenStorageRemovalFails_isStillAcknowledged() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = pendingAsset();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        mockOwner();
        doThrow(new RuntimeException("storage down")).when(storage).deleteObject(asset.getObjectKey());

        service.delete(asset.getId(), authentication);

        verify(repository).delete(asset);
    }

    // ---- G3: verified object destruction is required before PURGED ----

    @Test
    void g3_destroyObjectsForErasure_deletesTheExactKnownKeys() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        java.util.List<String> keys = java.util.List.of("listings/1/a.jpg", "listings/1/a.jpg/thumb");

        service.destroyObjectsForErasure(keys);

        verify(storage).deleteObjects(keys);
    }

    @Test
    void g3_destroyObjectsForErasure_unconfiguredChannelFailsClosed() {
        when(storageProvider.getIfAvailable()).thenReturn(null);

        assertThrows(ServiceUnavailableException.class,
                () -> service.destroyObjectsForErasure(java.util.List.of("listings/1/a.jpg")));

        verifyNoInteractions(storage);
    }

    @Test
    void g3_destroyObjectsForErasure_emptyKeysDoNothing() {
        service.destroyObjectsForErasure(java.util.List.of());
        service.destroyObjectsForErasure(null);
        verifyNoInteractions(storage, storageProvider);
    }

    @Test
    void g3_destroyObjectsForErasure_storageFailurePropagatesForRetry() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        doThrow(new RuntimeException("storage down")).when(storage)
                .deleteObjects(java.util.List.of("listings/1/a.jpg"));

        assertThrows(RuntimeException.class,
                () -> service.destroyObjectsForErasure(java.util.List.of("listings/1/a.jpg")));

        verify(storage).deleteObjects(java.util.List.of("listings/1/a.jpg"));
    }

    // ------------------------------------------------------------------
    // D3 closure (roadmap §8, internal-free-work-plan §4): the thumbnail
    // failure counter — every failure is counted by its measured source
    // and ALWAYS propagates (the framework-owned FAILED marking and retry
    // are untouched; counting never swallows).
    // ------------------------------------------------------------------

    /** A real JPEG wider than the 640 default bound (induces a real scale). */
    private static byte[] wideJpeg() throws Exception {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
                800, 400, java.awt.image.BufferedImage.TYPE_INT_RGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "jpeg", out);
        return out.toByteArray();
    }

    /**
     * Real PNG-with-alpha bytes: under a jpeg declaration the decode
     * succeeds, the scale succeeds, and the JPEG writer rejects the ARGB
     * raster ("Bogus input colorspace", measured) — the realistic
     * encode-stage failure of a declared-type/actual-bytes mismatch.
     */
    private static byte[] pngWithAlpha() throws Exception {
        java.awt.image.BufferedImage image = new java.awt.image.BufferedImage(
                800, 400, java.awt.image.BufferedImage.TYPE_INT_ARGB);
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private MediaAsset uploadedAsset() {
        MediaAsset asset = pendingAsset();
        asset.markUploaded();
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));
        return asset;
    }

    @ParameterizedTest
    @EnumSource(value = MediaAssetStatus.class, names = {"PENDING_UPLOAD", "PURGE_PENDING", "PURGED"})
    void processThumbnail_whenAssetIsNotUploadedOrAlreadyPurging_doesNotReadCreateDerivativeOrSave(
            MediaAssetStatus status) {
        MediaAsset asset = pendingAsset();
        org.springframework.test.util.ReflectionTestUtils.setField(asset, "status", status);
        when(repository.findByIdForUpdate(asset.getId())).thenReturn(Optional.of(asset));

        service.processThumbnail(asset.getId());

        verifyNoInteractions(storageProvider);
        verify(storage, never()).getObject(anyString());
        verify(storage, never()).putObject(anyString(), anyString(), any(byte[].class));
        verify(repository, never()).save(any(MediaAsset.class));
    }

    @Test
    void processThumbnail_whenStorageFetchFails_countsFetchAndPropagates() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = uploadedAsset();
        when(storage.getObject(asset.getObjectKey())).thenThrow(new RuntimeException("storage read failed"));

        assertThrows(RuntimeException.class, () -> service.processThumbnail(asset.getId()));

        assertThat(meterRegistry.get(MediaThumbnailMetrics.FAILURE_COUNTER)
                .tag(MediaThumbnailMetrics.REASON_TAG, "storage-fetch").counter().count())
                .as("the fetch-stage failure is counted")
                .isEqualTo(1.0);
        assertThat(asset.getThumbObjectKey())
                .as("no thumb pointer is pinned on failure — the retry owns it")
                .isNull();
    }

    @Test
    void processThumbnail_whenBytesAreUndecodable_countsDecodeAndPropagates() {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = uploadedAsset();
        when(storage.getObject(asset.getObjectKey())).thenReturn("not an image".getBytes());

        assertThrows(IllegalStateException.class, () -> service.processThumbnail(asset.getId()));

        assertThat(meterRegistry.get(MediaThumbnailMetrics.FAILURE_COUNTER)
                .tag(MediaThumbnailMetrics.REASON_TAG, "decode").counter().count())
                .as("the decode-stage failure is counted")
                .isEqualTo(1.0);
        assertThat(asset.getThumbObjectKey()).isNull();
    }

    @Test
    void processThumbnail_whenContentTypeMismatchesBytes_countsEncodeAndPropagates() throws Exception {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = uploadedAsset();
        // declared image/jpeg, actual bytes PNG-with-alpha — decodes fine,
        // dies at the JPEG writer: the measured encode-stage failure.
        when(storage.getObject(asset.getObjectKey())).thenReturn(pngWithAlpha());

        assertThrows(IllegalStateException.class, () -> service.processThumbnail(asset.getId()));

        assertThat(meterRegistry.get(MediaThumbnailMetrics.FAILURE_COUNTER)
                .tag(MediaThumbnailMetrics.REASON_TAG, "encode").counter().count())
                .as("the encode-stage failure is counted")
                .isEqualTo(1.0);
        assertThat(asset.getThumbObjectKey()).isNull();
    }

    @Test
    void processThumbnail_whenThumbnailStoreFails_countsStoreAndPropagates() throws Exception {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = uploadedAsset();
        when(storage.getObject(asset.getObjectKey())).thenReturn(wideJpeg());
        doThrow(new RuntimeException("storage write failed"))
                .when(storage).putObject(anyString(), anyString(), any(byte[].class));

        assertThrows(RuntimeException.class, () -> service.processThumbnail(asset.getId()));

        assertThat(meterRegistry.get(MediaThumbnailMetrics.FAILURE_COUNTER)
                .tag(MediaThumbnailMetrics.REASON_TAG, "store").counter().count())
                .as("the store-stage failure is counted")
                .isEqualTo(1.0);
        assertThat(asset.getThumbObjectKey()).isNull();
    }

    @Test
    void processThumbnail_onSuccess_countsNoFailure() throws Exception {
        when(storageProvider.getIfAvailable()).thenReturn(storage);
        MediaAsset asset = uploadedAsset();
        when(storage.getObject(asset.getObjectKey())).thenReturn(wideJpeg());
        when(repository.save(any())).thenAnswer(inv -> inv.getArgument(0));

        service.processThumbnail(asset.getId());

        assertThat(meterRegistry.getMeters())
                .as("success registers no failure counter at all")
                .isEmpty();
        assertThat(asset.getThumbObjectKey()).isEqualTo(asset.getObjectKey() + "/thumb");
    }
}
