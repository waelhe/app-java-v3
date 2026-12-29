package com.marketplace.media;

import test.config.IntegrationContainers;

import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.PostLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ReviewLookupPort;
import com.marketplace.shared.api.ProviderSummary;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The full happy-path flow against a real database (test profile: create-drop
 * schema from the entity mappings) with the storage channel mocked at its SDK
 * boundary: request a presigned upload, confirm after storage verification,
 * read back through the listing, delete. The repository, entity lifecycle,
 * Envers auditing and the object ownership rules all run for real.
 *
 * <p><b>Per-method identities:</b> {@code @ApplicationModuleTest} is
 * meta-annotated {@code @TestInstance(PER_CLASS)} (verified in the official
 * spring-modulith-test 2.1.1 bytecode) — ONE instance serves every method, and
 * the database is shared without rollback. Test identities are therefore
 * allocated INSIDE each method, never as instance fields.
 */
@ApplicationModuleTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Import(test.config.ModuleTestConfig.class)
@WithMockUser(roles = "PROVIDER")
class MediaUploadFlowIntegrationTest {

    @Container
    @ServiceConnection
    @SuppressWarnings({"resource", "rawtypes"}) // Lifecycle managed by @Testcontainers; raw type matches the established container pattern.
    static PostgreSQLContainer postgres = IntegrationContainers.postgres();

    @Container
    @ServiceConnection
    @SuppressWarnings({"resource"}) // Lifecycle managed by @Testcontainers; connection details via RedisContainerConnectionDetailsFactory.
    static GenericContainer<?> redis = IntegrationContainers.redis();

    @MockitoBean
    CurrentUserProvider currentUserProvider;

    @MockitoBean
    ListingPriceProvider listingPriceProvider;

    /** R5: the publication-state gate's port — public by default (the read path the flow exercises). */
    @MockitoBean
    com.marketplace.shared.api.ListingPublicStatePort listingPublicStatePort;

    @MockitoBean
    ProviderLookupPort providerLookupPort;

    /**
     * W1 (§4.4): {@code ReviewMediaService} resolves the review's author
     * through {@code ReviewLookupPort}. {@code @ApplicationModuleTest} boots
     * the media module alone, so the reviews module's adapter is not in this
     * context — every cross-module port this test needs is a @MockitoBean
     * above, and this is the one W1 added.
     */
    @MockitoBean
    ReviewLookupPort reviewLookupPort;

    // The A-11-era constructor arm: MediaService resolves the store
    // product through ProductLookupPort — the catalog module's adapter,
    // outside this module slice. The measured context-load failure of
    // 2026-10-09 ("required a bean of type 'ProductLookupPort'") closes
    // here — the same cross-module-port convention every field above
    // follows.
    @MockitoBean
    com.marketplace.shared.api.ProductLookupPort productLookupPort;

    /**
     * G3 review round (the erasure-race findings): the identity seam the
     * upload gate reads — the account status behind the owner. The default
     * below answers a LIVE account for every id; tests asserting the
     * erasure refusal override it.
     */
    @MockitoBean
    com.marketplace.shared.api.UserLookupPort userLookupPort;

    /** L48: the post-target seam — mocked at the media module slice (community implements it in the full app). */
    @MockitoBean
    PostLookupPort postLookupPort;
    @MockitoBean
    S3MediaStorage storage;

    /**
     * L28: the listener bean is replaced with a mock so the async AFTER_COMMIT
     * processing never races this test — the pipeline runs via the direct
     * processThumbnail call in step 3b below (deterministic), and background
     * listeners can no longer interact with the shared storage mock or trip
     * optimistic locks on rows this test soft-deletes.
     */
    @MockitoBean
    MediaThumbnailListener thumbnailListener;

    @Autowired
    private MediaService mediaService;

    @Autowired
    private MediaAssetRepository mediaAssetRepository;

    @Autowired
    private MediaPurgeStateService mediaPurgeStateService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    /**
     * Stubs ownership for the media flow: the user-owned provider profile
     * ({@code findByUserId}, A1) plus the listing price info.
     */
    private void mockOwner(UUID userId, UUID providerId, UUID listingId) {
        when(currentUserProvider.getCurrentUserId(any())).thenReturn(userId);
        when(currentUserProvider.isAdmin(any())).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", userId)));
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        // R5: the seeded listing reads on the public surface — the upload
        // flow's read path serves it without consulting identity.
        org.mockito.Mockito.lenient()
                .when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(true);
    }

    /**
     * L28: a small (320×200) valid JPEG — within the default 640 bound, so
     * the thumbnail pipeline keeps the original as its own thumb.
     */
    private static byte[] smallJpeg() {
        try {
            java.awt.image.BufferedImage image =
                    new java.awt.image.BufferedImage(320, 200, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("test fixture failed to encode a JPEG", ex);
        }
    }

    /** A processable source wider than the configured 640-pixel thumbnail bound. */
    private static byte[] largeJpeg() {
        try {
            java.awt.image.BufferedImage image =
                    new java.awt.image.BufferedImage(1280, 800, java.awt.image.BufferedImage.TYPE_INT_RGB);
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            javax.imageio.ImageIO.write(image, "jpeg", out);
            return out.toByteArray();
        } catch (java.io.IOException ex) {
            throw new IllegalStateException("test fixture failed to encode a large JPEG", ex);
        }
    }

    /**
     * Wait for the purge transaction to be visibly blocked by PostgreSQL on
     * the row lock held by the thumbnail transaction. A start latch alone
     * would only prove that both tasks were scheduled, not that the critical
     * section actually overlapped.
     */
    private void awaitPostgresRowLockWait(int backendPid, java.util.concurrent.Future<?> purge,
                                         java.util.concurrent.CompletableFuture<Integer> workerBackendPid)
            throws Exception {
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Boolean waiting = jdbcTemplate.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM pg_stat_activity "
                            + "WHERE pid = ? AND wait_event_type = 'Lock')",
                    Boolean.class, backendPid);
            if (Boolean.TRUE.equals(waiting)) {
                // Nitpick (CodeRabbit full review 2026-11-30): 'Lock' waiting
                // alone proves only that the purge blocks on SOME lock. The
                // worker's identity is now DIRECTLY proven (round 9,
                // 2026-12-01): the thenAnswer above captured the worker's
                // own pg_backend_pid from inside its REQUIRES_NEW transaction
                // — the purge session's pg_blocking_pids must contain exactly
                // that pid, and it must be parked 'idle in transaction' on a
                // client backend (it holds the media row lock and is parked
                // on the allowThumbnailWrite latch; the purge's own session is
                // 'active' waiting on this very lock; the test's jdbcTemplate
                // reads are auto-commit, never idle-in-transaction).
                Integer blockingWorkerPid = jdbcTemplate.queryForObject(
                        "SELECT a.pid FROM pg_stat_activity a "
                                + "WHERE a.pid = ANY(pg_blocking_pids(?)) "
                                + "AND a.state = 'idle in transaction' "
                                + "AND a.backend_type = 'client backend' "
                                + "LIMIT 1",
                        Integer.class, backendPid);
                Integer workerPid = workerBackendPid.isDone()
                        ? workerBackendPid.get() : null;
                if (blockingWorkerPid != null && workerPid != null
                        && blockingWorkerPid.equals(workerPid)) {
                    // Round 9 (2026-12-01, the 7yfy finding): WHICH statement
                    // is blocked matters — the proof must pin that the
                    // KEY-CAPTURE SELECT (… FOR UPDATE) is the waiting
                    // statement, not the later state UPDATE. If the FOR
                    // UPDATE were dropped from the capture query, the purge
                    // would only block later at the state update and every
                    // other assertion could still pass without the capture
                    // ever waiting on the worker. pg_stat_activity.query of a
                    // blocked session is the currently-executing (blocked)
                    // statement — require it to be the capture query on
                    // media_assets carrying FOR UPDATE.
                    String blockedStatement = jdbcTemplate.queryForObject(
                            "SELECT query FROM pg_stat_activity WHERE pid = ?",
                            String.class, backendPid);
                    org.assertj.core.api.Assertions.assertThat(blockedStatement)
                            .as("the purge session's blocked statement is the key-capture "
                                    + "SELECT ... FROM media_assets ... FOR UPDATE, not the "
                                    + "state UPDATE")
                            .containsIgnoringCase("FOR UPDATE")
                            .containsIgnoringCase("media_assets")
                            .doesNotContainIgnoringCase("UPDATE media_assets SET");
                    return;
                }
            }
            if (purge.isDone()) {
                // Surface the task's exception first when it failed; otherwise
                // completing here means the purge did not wait on the row.
                purge.get();
                throw new AssertionError("account purge completed while thumbnail held the media row lock");
            }
            Thread.sleep(20);
        }
        throw new AssertionError(
                "account purge never became a PostgreSQL lock waiter blocked by the parked thumbnail worker");
    }


    @BeforeEach
    void everyAccountIsLiveByDefault() {
        // G3 review round: the erasure gate's default — a live account
        // (pseudonymizedAt = null); erasure-refusal tests override this stub.
        org.mockito.Mockito.lenient()
                .when(userLookupPort.findById(org.mockito.ArgumentMatchers.any(UUID.class)))
                .thenAnswer(inv -> java.util.Optional.of(new com.marketplace.shared.api.UserSummary(
                        inv.getArgument(0), "owner@example.com", "Owner", "USER",
                        java.time.Instant.EPOCH, java.time.Instant.EPOCH, null)));
    }

    @Test
    void requestConfirmListDelete_fullLifecycle() {
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn("https://storage.example/signed-put");
        when(storage.verifyUploaded(anyString(), anyString(), any(Long.class))).thenReturn(true);
        when(storage.presignDownload(anyString()))
                .thenReturn("https://storage.example/signed-get");
        // L28: the confirm call now publishes MediaUploadedEvent — the async
        // listener will fetch the object; stub it with a small valid JPEG so
        // the background pipeline succeeds quietly (no duplicate stored,
        // thumb = original within the bound).
        when(storage.getObject(anyString())).thenReturn(smallJpeg());

        // 1) request: row persisted PENDING with server-generated key
        var view = mediaService.requestUpload(listingId, "image/jpeg", 2048L, null);
        assertThat(view.uploadUrl()).isEqualTo("https://storage.example/signed-put");
        assertThat(view.objectKey()).startsWith("media-upload-staging/");
        assertThat(view.urlLifetime()).isEqualTo(Duration.ofMinutes(15));

        var persisted = mediaAssetRepository.findById(view.mediaId()).orElseThrow();
        assertThat(persisted.getStatus()).isEqualTo(MediaAssetStatus.PENDING_UPLOAD);
        assertThat(persisted.getListingId()).isEqualTo(listingId);
        assertThat(persisted.getPosition()).isEqualTo(1);
        assertThat(persisted.getObjectKey()).startsWith("listings/" + listingId + "/").endsWith(".jpg");
        assertThat(persisted.getUploadObjectKey()).isEqualTo(view.objectKey());

        // 2) confirm: verified by storage, transitions to UPLOADED — the
        // response's thumbUrl is null by contract (the listener runs AFTER_COMMIT)
        // Nitpick-1 (CodeRabbit round 8, 2026-12-01T06:14:18Z): the presign
        // mock answers the same URL for every key, so the state assertions
        // alone could not prove the confirm invoked the promotion at all.
        // This verification binds the request's result to the copy call: the
        // staging key the view returned IS the copy source, the row's final
        // key IS the copy destination — and the read link is signed for the
        // FINAL key (never the staging one).
        var confirmed = mediaService.confirmUpload(view.mediaId(), null);
        assertThat(confirmed.status()).isEqualTo("UPLOADED");
        assertThat(confirmed.downloadUrl()).isEqualTo("https://storage.example/signed-get");
        assertThat(confirmed.thumbUrl()).isNull();
        org.mockito.Mockito.verify(storage).copyVerifiedObject(
                org.mockito.ArgumentMatchers.eq(view.objectKey()),
                org.mockito.ArgumentMatchers.eq(persisted.getObjectKey()),
                org.mockito.ArgumentMatchers.eq("image/jpeg"),
                org.mockito.ArgumentMatchers.eq(2048L));
        org.mockito.ArgumentCaptor<String> downloadKey =
                org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.atLeastOnce())
                .presignDownload(downloadKey.capture());
        assertThat(downloadKey.getAllValues())
                .as("the read link is signed for the row's final key, not the staging key")
                .contains(persisted.getObjectKey())
                .doesNotContain(view.objectKey());
        var uploadedAsset = mediaAssetRepository.findById(view.mediaId()).orElseThrow();
        assertThat(uploadedAsset.getStatus()).isEqualTo(MediaAssetStatus.UPLOADED);
        assertThat(uploadedAsset.getUploadObjectKey()).isEqualTo(view.objectKey());
        assertThat(uploadedAsset.getObjectKey()).startsWith("listings/" + listingId + "/");

        // 3) read path: only UPLOADED assets, presigned per call — thumbUrl
        // still null until processing runs (L28)
        var listing = mediaService.listByListing(listingId, null);
        assertThat(listing).hasSize(1);
        assertThat(listing.get(0).id()).isEqualTo(view.mediaId());
        assertThat(listing.get(0).thumbUrl()).isNull();

        // 3b) L28: process the thumbnail (the listener's command, called
        // directly for determinism) — the small original keeps itself as
        // thumb, and the read then returns both links.
        mediaService.processThumbnail(view.mediaId());
        var afterProcessing = mediaService.listByListing(listingId, null);
        assertThat(afterProcessing.get(0).thumbUrl())
                .isEqualTo("https://storage.example/signed-get");
        assertThat(mediaAssetRepository.findById(view.mediaId()).orElseThrow()
                .getThumbObjectKey()).isEqualTo(uploadedAsset.getObjectKey());

        // 4) delete: soft-deleted record, storage object removed best-effort
        mediaService.delete(view.mediaId(), null);
        assertThat(mediaAssetRepository.findById(view.mediaId())).isEmpty();
        assertThat(mediaService.listByListing(listingId, null)).isEmpty();
    }

    @Test
    void secondAssetGetsNextPosition() {
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        when(storage.presignDownload(anyString())).thenReturn("https://g");

        var first = mediaService.requestUpload(listingId, "image/png", 100L, null);
        var second = mediaService.requestUpload(listingId, "image/png", 100L, null);

        assertThat(mediaAssetRepository.findById(first.mediaId()).orElseThrow().getPosition()).isEqualTo(1);
        assertThat(mediaAssetRepository.findById(second.mediaId()).orElseThrow().getPosition()).isEqualTo(2);
    }

    @Test
    void concurrentUploadsForTheSameListingGetDistinctPositions() throws Exception {
        // CodeRabbit #241: countByListingId()+1 inside a transaction does not
        // serialize concurrent transactions — four simultaneous uploads for
        // one listing would read the same count and persist duplicate
        // positions. The pg_advisory_xact_lock in the repository makes the
        // allocation exclusive per listing; this test fails without it (with
        // high probability at 4 racers) and always passes with it.
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");

        // @WithMockUser binds the SecurityContext to the TEST thread only —
        // the worker threads must carry the same authentication through the
        // @PreAuthorize gate.
        org.springframework.security.core.Authentication authentication =
                org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
        assertThat(authentication).as("the class-level @WithMockUser must be active").isNotNull();

        int racers = 4;
        var startGate = new java.util.concurrent.CountDownLatch(1);
        // CodeRabbit #242 round 2: without a ready gate, startGate.countDown()
        // can fire before every worker reaches await() — the uploads then run
        // serially and the test passes without exercising the race at all.
        var readyGate = new java.util.concurrent.CountDownLatch(racers);
        var ids = new java.util.ArrayList<java.util.concurrent.Future<UUID>>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(racers)) {
            for (int i = 0; i < racers; i++) {
                ids.add(pool.submit(() -> {
                    try {
                        org.springframework.security.core.context.SecurityContextHolder.setContext(
                                org.springframework.security.core.context.SecurityContextHolder
                                        .createEmptyContext());
                        org.springframework.security.core.context.SecurityContextHolder.getContext()
                                .setAuthentication(authentication);
                        readyGate.countDown();
                        startGate.await();
                        return mediaService.requestUpload(listingId, "image/png", 100L, null).mediaId();
                    } finally {
                        org.springframework.security.core.context.SecurityContextHolder.clearContext();
                    }
                }));
            }
            assertThat(readyGate.await(30, java.util.concurrent.TimeUnit.SECONDS))
                    .as("every racer must be parked at the start gate before the race starts")
                    .isTrue();
            startGate.countDown();
            var positions = new java.util.ArrayList<Integer>();
            for (var id : ids) {
                positions.add(mediaAssetRepository
                        .findById(id.get(30, java.util.concurrent.TimeUnit.SECONDS))
                        .orElseThrow()
                        .getPosition());
            }
            assertThat(positions)
                    .as("the advisory lock serializes position allocation — no duplicates")
                    .doesNotHaveDuplicates()
                    .containsExactlyInAnyOrder(1, 2, 3, 4);
        }
    }

    @Test
    void confirmWithoutStorageVerification_staysPending() {
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        // F3 (the full review 2026-11-28): the staging path's anti-forgery gate
        // is now the atomic conditional copy itself — copyVerifiedObject's
        // precise 404-shaped BadRequest ("Staged upload is no longer available
        // for confirmation") replaces the old outer verifyUploaded HEAD's
        // generic false on this journey's staging key.
        org.mockito.Mockito.doThrow(new com.marketplace.shared.api.BadRequestException(
                        "Staged upload is no longer available for confirmation"))
                .when(storage).copyVerifiedObject(anyString(), anyString(), anyString(), any(Long.class));

        var view = mediaService.requestUpload(listingId, "image/webp", 512L, null);

        // F-A2 (CodeRabbit full review 2026-11-30): assert the rejection
        // explicitly — the old try/catch shape could swallow a confirm that
        // unexpectedly SUCCEEDED and still pass the row-status leg alone.
        assertThatThrownBy(() -> mediaService.confirmUpload(view.mediaId(), null))
                .isInstanceOf(com.marketplace.shared.api.BadRequestException.class)
                .hasMessage("Staged upload is no longer available for confirmation");
        assertThat(mediaAssetRepository.findById(view.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaAssetStatus.PENDING_UPLOAD);
    }

    @Test
    void accountErasureWaitsForInFlightThumbnailAndCapturesItsDerivativeKey() throws Exception {
        UUID userId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        // Listing ownership is carried as the authenticated user's id; using
        // the same id here mirrors CatalogController's create contract and
        // the MediaAsset.providerId account-erasure key.
        mockOwner(userId, userId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        when(storage.verifyUploaded(anyString(), anyString(), any(Long.class))).thenReturn(true);
        when(storage.presignDownload(anyString())).thenReturn("https://g");

        var upload = mediaService.requestUpload(listingId, "image/jpeg", 8192L, null);
        mediaService.confirmUpload(upload.mediaId(), null);
        MediaAsset uploaded = mediaAssetRepository.findById(upload.mediaId()).orElseThrow();
        assertThat(uploaded.getStatus()).isEqualTo(MediaAssetStatus.UPLOADED);
        String originalKey = uploaded.getObjectKey();
        String thumbnailKey = originalKey + "/thumb";
        String stagingKey = uploaded.getUploadObjectKey();

        var sourceReadStarted = new java.util.concurrent.CountDownLatch(1);
        var allowThumbnailWrite = new java.util.concurrent.CountDownLatch(1);
        // Round 9 (2026-12-01): capture the WORKER transaction's backend pid
        // from INSIDE its parked call — the thenAnswer executes on the worker
        // thread while its REQUIRES_NEW transaction is bound to that thread,
        // so this jdbcTemplate read joins the worker's own session and
        // answers its pg_backend_pid (the prior round's "cannot be captured"
        // note was wrong about this leg: the mock's answer is not the
        // transaction boundary, it runs INSIDE the transaction).
        var workerBackendPid = new java.util.concurrent.CompletableFuture<Integer>();
        when(storage.getObject(anyString())).thenAnswer(invocation -> {
            workerBackendPid.complete(jdbcTemplate.queryForObject(
                    "SELECT pg_backend_pid()", Integer.class));
            sourceReadStarted.countDown();
            if (!allowThumbnailWrite.await(30, java.util.concurrent.TimeUnit.SECONDS)) {
                throw new IllegalStateException("test did not release the thumbnail worker");
            }
            return largeJpeg();
        });

        var purgeBackendPid = new java.util.concurrent.CompletableFuture<Integer>();
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            try {
                var thumbnail = pool.submit(() -> mediaService.processThumbnail(upload.mediaId()));
                assertThat(sourceReadStarted.await(10, java.util.concurrent.TimeUnit.SECONDS))
                        .as("thumbnail worker must hold the media row lock before reading the source")
                        .isTrue();

                var purge = pool.submit(() ->
                        new org.springframework.transaction.support.TransactionTemplate(transactionManager)
                                .execute(status -> {
                                    Integer pid = jdbcTemplate.queryForObject(
                                            "SELECT pg_backend_pid()", Integer.class);
                                    purgeBackendPid.complete(pid);
                                    return mediaPurgeStateService.markPendingAndCollectKeys(userId);
                                }));
                int waitingPid = purgeBackendPid.get(10, java.util.concurrent.TimeUnit.SECONDS);
                awaitPostgresRowLockWait(waitingPid, purge, workerBackendPid);

                // The purge is now proven to be waiting on PostgreSQL's row
                // lock. Let the worker finish the derivative write and commit;
                // the purge must then observe and collect the new thumb key.
                allowThumbnailWrite.countDown();
                thumbnail.get(30, java.util.concurrent.TimeUnit.SECONDS);
                MediaPurgeStateService.PurgeBatch batch =
                        purge.get(30, java.util.concurrent.TimeUnit.SECONDS);

                assertThat(batch.mediaAssetIds()).containsExactly(upload.mediaId());
                assertThat(batch.objectKeys()).contains(originalKey, thumbnailKey, stagingKey);
                assertThat(mediaAssetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                        .isEqualTo(MediaAssetStatus.PURGE_PENDING);
                // The review round on 32a6ddd6: the pointer SAVE is proven,
                // not only the key's presence in the batch — the orphan-image
                // candidate (a null pointer with the key collected anyway) is
                // the next test's own leg; here the worker's write and the
                // pointer's persistence are the same journey.
                assertThat(mediaAssetRepository.findById(upload.mediaId()).orElseThrow()
                        .getThumbObjectKey()).isEqualTo(thumbnailKey);
                org.mockito.Mockito.verify(storage).putObject(
                        org.mockito.ArgumentMatchers.eq(thumbnailKey),
                        org.mockito.ArgumentMatchers.eq("image/jpeg"),
                        org.mockito.ArgumentMatchers.any(byte[].class));

                // The storage adapter receives the complete snapshot before
                // finalization; a successful deletion is the only path to PURGED.
                mediaService.destroyObjectsForErasure(batch.objectKeys());
                org.mockito.Mockito.verify(storage).deleteObjects(batch.objectKeys());
                // The FAMILY contract: base rows AND their Envers mirror rows.
                // This asset carries three revisions — the upload INSERT, the
                // confirmUpload UPDATE, and the thumbnail worker's committed
                // pointer save — so the finalize reports base 1 + mirrors 3 = 4.
                assertThat(mediaPurgeStateService.markPurged(userId, batch)).isEqualTo(4);
                assertThat(mediaAssetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                        .isEqualTo(MediaAssetStatus.PURGED);
            } finally {
                allowThumbnailWrite.countDown();
            }
        }
    }

    @Test
    void accountErasureCollectsOrphanedThumbnailWhenStorageWriteOutlivesPointerRollback() {
        UUID userId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, userId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        when(storage.verifyUploaded(anyString(), anyString(), any(Long.class))).thenReturn(true);
        when(storage.presignDownload(anyString())).thenReturn("https://g");

        var upload = mediaService.requestUpload(listingId, "image/jpeg", 128_000L, null);
        mediaService.confirmUpload(upload.mediaId(), null);
        MediaAsset uploaded = mediaAssetRepository.findById(upload.mediaId()).orElseThrow();
        String originalKey = uploaded.getObjectKey();
        String thumbnailKey = originalKey + "/thumb";
        String stagingKey = uploaded.getUploadObjectKey();
        when(storage.getObject(anyString())).thenReturn(largeJpeg());

        // Inject a database failure only when this asset's thumbnail pointer
        // changes. The external S3 PUT succeeds first and cannot roll back.
        String suffix = upload.mediaId().toString().replace("-", "");
        String triggerName = "fail_thumb_pointer_" + suffix;
        String functionName = triggerName + "_fn";
        jdbcTemplate.execute("CREATE FUNCTION " + functionName + "() RETURNS trigger AS $$ "
                + "BEGIN IF OLD.id = '" + upload.mediaId() + "'::uuid "
                + "AND NEW.thumb_object_key IS DISTINCT FROM OLD.thumb_object_key "
                + "AND NEW.thumb_object_key IS NOT NULL THEN "
                + "RAISE EXCEPTION 'injected thumbnail pointer update failure'; "
                + "END IF; RETURN NEW; END; $$ LANGUAGE plpgsql");
        try {
            jdbcTemplate.execute("CREATE TRIGGER " + triggerName
                    + " BEFORE UPDATE OF thumb_object_key ON media_assets FOR EACH ROW "
                    + "EXECUTE FUNCTION " + functionName + "()");
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> mediaService.processThumbnail(upload.mediaId()))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("injected thumbnail pointer update failure");
        } finally {
            jdbcTemplate.execute("DROP TRIGGER IF EXISTS " + triggerName + " ON media_assets");
            jdbcTemplate.execute("DROP FUNCTION IF EXISTS " + functionName + "()");
        }

        String persistedThumbnailKey = jdbcTemplate.queryForObject(
                "SELECT thumb_object_key FROM media_assets WHERE id = ?", String.class, upload.mediaId());
        assertThat(persistedThumbnailKey).isNull();
        assertThat(mediaAssetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaAssetStatus.UPLOADED);
        org.mockito.Mockito.verify(storage).putObject(
                org.mockito.ArgumentMatchers.eq(thumbnailKey),
                org.mockito.ArgumentMatchers.eq("image/jpeg"),
                org.mockito.ArgumentMatchers.any(byte[].class));

        MediaPurgeStateService.PurgeBatch batch = mediaPurgeStateService.markPendingAndCollectKeys(userId);
        assertThat(batch.objectKeys()).contains(originalKey, thumbnailKey, stagingKey);
        mediaService.destroyObjectsForErasure(batch.objectKeys());
        org.mockito.Mockito.verify(storage).deleteObjects(batch.objectKeys());
        // The FAMILY contract: base rows AND their Envers mirror rows. This
        // asset carries two committed revisions — the upload INSERT and the
        // confirmUpload UPDATE — the pointer save's revision is GONE with
        // the injected rollback (the test's own premise), so the finalize
        // reports base 1 + mirrors 2 = 3.
        assertThat(mediaPurgeStateService.markPurged(userId, batch)).isEqualTo(3);
        assertThat(mediaAssetRepository.findById(upload.mediaId()).orElseThrow().getStatus())
                .isEqualTo(MediaAssetStatus.PURGED);
    }

    @Test
    void purgeFinalizesOnlyRowsCapturedByItsOwnBatch_whenAnOverlappingPurgeFindsNewRows() {
        UUID ownerId = UUID.randomUUID();
        UUID firstListingId = UUID.randomUUID();
        MediaAsset first = mediaAssetRepository.save(MediaAsset.create(
                firstListingId, ownerId,
                "listings/" + firstListingId + "/first.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 2048L, 1));

        // Purge A commits its snapshot and leaves its rows retryable before S3 I/O.
        var firstBatch = mediaPurgeStateService.markPendingAndCollectKeys(ownerId);
        assertThat(firstBatch.mediaAssetIds()).containsExactly(first.getId());

        // A second row is created and captured by overlapping purge B before A finalizes.
        UUID secondListingId = UUID.randomUUID();
        MediaAsset second = mediaAssetRepository.save(MediaAsset.create(
                secondListingId, ownerId,
                "listings/" + secondListingId + "/second.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 4096L, 1));
        var secondBatch = mediaPurgeStateService.markPendingAndCollectKeys(ownerId);
        assertThat(secondBatch.mediaAssetIds()).containsExactlyInAnyOrder(first.getId(), second.getId());

        // A's successful deletion may finalize only A's captured row. B remains
        // PURGE_PENDING until B's own storage deletion is confirmed. The FAMILY
        // contract counts the base row plus its single Envers revision (the
        // seeding save), so A's finalize reports base 1 + mirror 1 = 2.
        assertThat(mediaPurgeStateService.markPurged(ownerId, firstBatch)).isEqualTo(2);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_assets WHERE id = ?", String.class, first.getId()))
                .isEqualTo("PURGED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_assets WHERE id = ?", String.class, second.getId()))
                .isEqualTo("PURGE_PENDING");

        // B's own finalize: the first row is already terminal PURGED (the base
        // UPDATE's status = 'PURGE_PENDING' predicate skips it) and its audit
        // row already left with A's finalize, so B reports the second row's
        // base 1 + its single remaining revision 1 = 2.
        assertThat(mediaPurgeStateService.markPurged(ownerId, secondBatch)).isEqualTo(2);
    }

}
