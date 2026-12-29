package com.marketplace.media;

import test.config.IntegrationContainers;

import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.MediaUploadedEvent;
import com.marketplace.shared.api.PostLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ReviewLookupPort;
import com.marketplace.shared.api.ProviderSummary;
import com.marketplace.shared.security.CurrentUserProvider;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * L28 (feature-expansion roadmap §5): the thumbnail pipeline against a real
 * database (test profile) with the storage channel mocked at its SDK boundary
 * — the MediaUploadFlowIntegrationTest harness pattern. Every acceptance
 * criterion of the roadmap item is pinned here:
 * <ol>
 *   <li>(1) JPEG confirmed ⇒ a thumbnail object is stored with width ≤ the
 *       bound and both read links work (original + thumb);</li>
 *   <li>(2) a processing failure propagates — the upload stays UPLOADED, the
 *       caller (the listener) lets the publication go FAILED for the
 *       documented resubmission retry (debt D3), and a later retry succeeds;</li>
 *   <li>(3) processing happens outside the request thread by design — the
 *       listener dispatch is the framework's AFTER_COMMIT async path (the
 *       delegate call is proven directly);</li>
 *   <li>(4) a non-processable MIME (gif) ⇒ thumb = original, no failure, no
 *       duplicate object.</li>
 * </ol>
 */
@ApplicationModuleTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Import(test.config.ModuleTestConfig.class)
@WithMockUser(roles = "PROVIDER")
class MediaThumbnailIntegrationTest {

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

    /** L48: the post-target seam — mocked at the media module slice (community implements it in the full app). */
    @MockitoBean
    PostLookupPort postLookupPort;
    /**
     * G3 review round (the erasure-race findings): the identity seam the
     * upload gate reads — the account status behind the owner. The default
     * below answers a LIVE account for every id; tests asserting the
     * erasure refusal override it.
     */
    @MockitoBean
    com.marketplace.shared.api.UserLookupPort userLookupPort;

    @MockitoBean
    S3MediaStorage storage;

    /**
     * The listener bean is REPLACED with a mock so the async AFTER_COMMIT
     * dispatch never races these tests: the pipeline command
     * (processThumbnail) is invoked directly for determinism, and the
     * listener's delegation is proven by its own constructed-instance test
     * below. The dispatch itself (registry, async, REQUIRES_NEW) is
     * framework-owned machinery — covered by the existing event-publication
     * integration tests on real Flyway, the house precedent for every other
     * @ApplicationModuleListener.
     */
    @MockitoBean
    MediaThumbnailListener thumbnailListener;

    @Autowired
    private MediaService mediaService;

    @Autowired
    private MediaAssetRepository mediaAssetRepository;

    /**
     * D3: the module slice's live MeterRegistry — the failure counter's
     * channel. Shared by the cached slice context, so assertions read
     * deltas, never absolute counts.
     */
    @Autowired
    private MeterRegistry meterRegistry;

    private double thumbnailFailureCount(String reason) {
        io.micrometer.core.instrument.Counter counter = meterRegistry
                .find(MediaThumbnailMetrics.FAILURE_COUNTER)
                .tag(MediaThumbnailMetrics.REASON_TAG, reason)
                .counter();
        return counter == null ? 0.0 : counter.count();
    }

    private void mockOwner(UUID userId, UUID providerId, UUID listingId) {
        when(currentUserProvider.getCurrentUserId(any())).thenReturn(userId);
        when(currentUserProvider.isAdmin(any())).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", userId)));
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        // R5: the flow's listing reads on the public surface — the gate
        // stays open for the read path this test exercises.
        org.mockito.Mockito.lenient()
                .when(listingPublicStatePort.isPubliclyVisible(listingId)).thenReturn(true);
    }

    /** A real 2000×1000 JPEG — wider than the 640 default bound. */
    private static byte[] wideJpeg() throws Exception {
        BufferedImage image = new BufferedImage(2000, 1000, BufferedImage.TYPE_INT_RGB);
        java.util.Random random = new java.util.Random(42);
        for (int y = 0; y < 1000; y++) {
            for (int x = 0; x < 2000; x++) {
                image.setRGB(x, y, random.nextInt());
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", out);
        return out.toByteArray();
    }

    /** request + confirm an upload, returning the persisted asset. */
    private MediaAsset confirmedAsset(String contentType) {
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        when(storage.verifyUploaded(anyString(), anyString(), any(Long.class))).thenReturn(true);
        when(storage.presignDownload(anyString())).thenReturn("https://signed-get");

        var view = mediaService.requestUpload(listingId, contentType, 2048L, null);
        mediaService.confirmUpload(view.mediaId(), null);
        return mediaAssetRepository.findById(view.mediaId()).orElseThrow();
    }


    @org.junit.jupiter.api.BeforeEach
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
    @DisplayName("(1) confirmed JPEG gets a real scaled thumbnail object and both read links")
    void jpegGetsScaledThumbnail() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        when(storage.getObject(asset.getObjectKey())).thenReturn(wideJpeg());

        mediaService.processThumbnail(asset.getId());

        ArgumentCaptor<byte[]> stored = ArgumentCaptor.forClass(byte[].class);
        verify(storage).putObject(eq(asset.getObjectKey() + "/thumb"), eq("image/jpeg"), stored.capture());
        BufferedImage thumb = ImageIO.read(new ByteArrayInputStream(stored.getValue()));
        assertThat(thumb.getWidth()).as("thumbnail width must honor the bound").isLessThanOrEqualTo(640);
        assertThat(thumb.getHeight()).as("aspect ratio must be preserved").isEqualTo(320);

        MediaAsset persisted = mediaAssetRepository.findById(asset.getId()).orElseThrow();
        assertThat(persisted.getThumbObjectKey()).isEqualTo(asset.getObjectKey() + "/thumb");

        var views = mediaService.listByListing(asset.getListingId(), null);
        assertThat(views).hasSize(1);
        assertThat(views.get(0).downloadUrl()).isEqualTo("https://signed-get");
        assertThat(views.get(0).thumbUrl()).as("the read returns both links").isEqualTo("https://signed-get");
    }

    @Test
    @DisplayName("confirm response carries null thumbUrl — the listener runs AFTER_COMMIT")
    void confirmResponseHasNullThumb() {
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://u");
        when(storage.verifyUploaded(anyString(), anyString(), any(Long.class))).thenReturn(true);
        when(storage.presignDownload(anyString())).thenReturn("https://signed-get");
        UUID userId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        mockOwner(userId, providerId, listingId);

        var view = mediaService.requestUpload(listingId, "image/jpeg", 2048L, null);
        var confirmed = mediaService.confirmUpload(view.mediaId(), null);

        assertThat(confirmed.status()).isEqualTo("UPLOADED");
        assertThat(confirmed.thumbUrl()).as("processing has not run when the confirm response is built").isNull();
    }

    @Test
    @DisplayName("idempotent: a re-run (resubmission) stores nothing and flips no pointer")
    void idempotentOnRerun() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        when(storage.getObject(asset.getObjectKey())).thenReturn(wideJpeg());

        mediaService.processThumbnail(asset.getId());
        mediaService.processThumbnail(asset.getId());

        verify(storage, times(1)).putObject(anyString(), anyString(), any(byte[].class));
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .isEqualTo(asset.getObjectKey() + "/thumb");
    }

    @Test
    @DisplayName("(2) processing failure propagates (publication FAILED, retried) and the upload stays UPLOADED")
    void failurePropagatesThenRetrySucceeds() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        // ONE stateful stub for the whole scenario: null bytes = storage read
        // failure; setting the bytes = the storage "recovered" for the
        // documented retry. (Re-stubbing the same method+args with when()
        // would execute the previous thenThrow inside the second when() call
        // itself — the known Mockito re-stubbing gotcha; the Answer keeps the
        // scenario deterministic.)
        java.util.concurrent.atomic.AtomicReference<byte[]> storedBytes =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(storage.getObject(anyString())).thenAnswer(invocation -> {
            byte[] bytes = storedBytes.get();
            if (bytes == null) {
                throw new RuntimeException("storage read failed");
            }
            return bytes;
        });

        assertThatThrownBy(() -> mediaService.processThumbnail(asset.getId()))
                .isInstanceOf(RuntimeException.class);
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getStatus())
                .as("the upload itself already committed — it stays UPLOADED")
                .isEqualTo(MediaAssetStatus.UPLOADED);
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .as("no thumb pointer is pinned on failure — the retry owns it")
                .isNull();

        // The documented resubmission semantics: the next attempt (storage
        // recovered) completes the pipeline — debt D3's bounded retry.
        storedBytes.set(wideJpeg());
        mediaService.processThumbnail(asset.getId());
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .isEqualTo(asset.getObjectKey() + "/thumb");
    }

    @Test
    @DisplayName("D3 closure: a pipeline failure is counted by source; the successful retry adds no count")
    void failureIsCountedBySourceAndRetryDoesNotDoubleCount() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        double fetchBefore = thumbnailFailureCount("storage-fetch");
        double decodeBefore = thumbnailFailureCount("decode");
        java.util.concurrent.atomic.AtomicReference<byte[]> storedBytes =
                new java.util.concurrent.atomic.AtomicReference<>();
        when(storage.getObject(anyString())).thenAnswer(invocation -> {
            byte[] bytes = storedBytes.get();
            if (bytes == null) {
                throw new RuntimeException("storage read failed");
            }
            return bytes;
        });

        assertThatThrownBy(() -> mediaService.processThumbnail(asset.getId()))
                .isInstanceOf(RuntimeException.class);
        assertThat(thumbnailFailureCount("storage-fetch"))
                .as("the fetch-stage failure is counted exactly once")
                .isEqualTo(fetchBefore + 1.0);

        // The documented resubmission semantics: the retry (storage
        // recovered) completes the pipeline without touching the counter.
        storedBytes.set(wideJpeg());
        mediaService.processThumbnail(asset.getId());
        assertThat(thumbnailFailureCount("storage-fetch")).isEqualTo(fetchBefore + 1.0);
        assertThat(thumbnailFailureCount("decode")).isEqualTo(decodeBefore);
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .isEqualTo(asset.getObjectKey() + "/thumb");
    }

    @Test
    @DisplayName("(4) non-processable MIME (gif) ⇒ thumb = original, no duplicate object, no failure")
    void gifKeepsOriginalAsThumb() {
        MediaAsset asset = confirmedAsset("image/gif");

        mediaService.processThumbnail(asset.getId());

        verify(storage, never()).putObject(anyString(), anyString(), any(byte[].class));
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .as("the thumbnail IS the original by design")
                .isEqualTo(asset.getObjectKey());
    }

    @Test
    @DisplayName("an already-small JPEG keeps the original as thumb (no duplicate object)")
    void smallJpegKeepsOriginalAsThumb() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        BufferedImage image = new BufferedImage(320, 200, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "jpeg", out);
        when(storage.getObject(asset.getObjectKey())).thenReturn(out.toByteArray());

        mediaService.processThumbnail(asset.getId());

        verify(storage, never()).putObject(anyString(), anyString(), any(byte[].class));
        assertThat(mediaAssetRepository.findById(asset.getId()).orElseThrow().getThumbObjectKey())
                .isEqualTo(asset.getObjectKey());
    }

    @Test
    @DisplayName("(3) the listener delegates to the pipeline command — the framework owns the async dispatch")
    void listenerDelegatesToThePipeline() {
        MediaService mockService = org.mockito.Mockito.mock(MediaService.class);
        MediaThumbnailListener listener = new MediaThumbnailListener(mockService);
        UUID mediaId = UUID.randomUUID();

        listener.onMediaUploaded(new MediaUploadedEvent(mediaId));

        verify(mockService).processThumbnail(mediaId);
        verifyNoInteractions(storage);
    }

    @Test
    @DisplayName("delete removes the thumbnail object too — only when it is distinct")
    void deleteRemovesDistinctThumbnail() throws Exception {
        MediaAsset asset = confirmedAsset("image/jpeg");
        when(storage.getObject(asset.getObjectKey())).thenReturn(wideJpeg());
        mediaService.processThumbnail(asset.getId());

        mediaService.delete(asset.getId(), null);

        verify(storage).deleteObject(asset.getObjectKey());
        verify(storage).deleteObject(asset.getObjectKey() + "/thumb");
        assertThat(mediaAssetRepository.findById(asset.getId())).isEmpty();
    }
}
