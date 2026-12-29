package com.marketplace.media;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.marketplace.shared.api.ProductLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ProviderSummary;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.security.CurrentUserProvider;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A-17 (compliance plan C.7 — the M1 store root): the media line's third
 * target — the product flow's contracts on the real service, the
 * {@code MediaServiceTest} idioms (storage mocked at the port line, the
 * object-key discipline asserted, the ownership gates pinned through the
 * provider-profile seam the listing flow itself uses).
 */
@ExtendWith(MockitoExtension.class)
class ProductMediaTargetTest {

    @Mock
    private MediaAssetRepository repository;
    @Mock
    private ObjectProvider<S3MediaStorage> storageProvider;
    @Mock
    private S3MediaStorage storage;
    @Mock
    private ProductLookupPort productLookupPort;
    @Mock
    private ProviderLookupPort providerLookupPort;
    @Mock
    private CurrentUserProvider currentUserProvider;
    private final com.marketplace.shared.api.UserLookupPort userLookupPort = mock(com.marketplace.shared.api.UserLookupPort.class);
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    @Mock
    private Authentication authentication;

    private MediaService service;
    private final UUID productId = UUID.randomUUID();
    private final UUID providerId = UUID.randomUUID();
    private final UUID ownerId = UUID.randomUUID();

    @BeforeEach
    void setUp() {
        MediaProperties properties = new MediaProperties(
                new MediaProperties.Storage("", "auto", "", "", "", false),
                new MediaProperties.Limits(10_485_760L, 10,
                        Set.of("image/jpeg", "image/png", "image/webp", "image/gif"),
                        Duration.ofMinutes(15), 640, 25_000_000L));
        service = new MediaService(repository, storageProvider, properties,
                null, null, providerLookupPort, null, productLookupPort, currentUserProvider,
                eventPublisher, new MediaThumbnailMetrics(new SimpleMeterRegistry()),
                Runnable::run, userLookupPort);
        // G3 review round: the erasure gate's default — a live account
        // (pseudonymizedAt = null). Tests asserting the refusal override it.
        org.mockito.Mockito.lenient()
                .when(userLookupPort.findById(org.mockito.ArgumentMatchers.any(UUID.class)))
                .thenAnswer(inv -> java.util.Optional.of(new com.marketplace.shared.api.UserSummary(
                        inv.getArgument(0), "owner@example.com", "Owner", "USER",
                        java.time.Instant.EPOCH, java.time.Instant.EPOCH, null)));
        lenient().when(storageProvider.getIfAvailable()).thenReturn(storage);
        lenient().when(productLookupPort.getProductInfo(productId))
                .thenReturn(new ProductLookupPort.ProductInfo(productId, providerId));
    }

    /** The MediaServiceTest mockOwner() pattern — the listing flow's own seam. */
    private void mockOwner() {
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(ownerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId))
                .thenReturn(Optional.of(new ProviderSummary(providerId, "P", "VERIFIED", ownerId)));
    }

    @Test
    void requestProductUploadPresignsUnderTheProductsNamespace() {
        mockOwner();
        when(repository.findMaxPositionByProductId(productId)).thenReturn(0);
        when(repository.save(any(MediaAsset.class)))
                .thenAnswer(invocation -> invocation.getArgument(0));
        when(storage.presignUpload(anyString(), anyString(), org.mockito.ArgumentMatchers.anyLong())).thenReturn("https://signed-put");

        MediaService.MediaUploadView view =
                service.requestProductUpload(productId, "image/jpeg", 1024L, authentication);

        // the staging-upload contract (the promotion series): the client
        // uploads to the STAGING key — the returned objectKey IS it — and
        // the products namespace is the asset's FINAL destination, assigned
        // at confirmation's CopyObject (MediaServiceTest pins the promote
        // flow itself: verifyUploaded → copyVerifiedObject(staging, final, contentType, sizeBytes) →
        // deleteObjects(staging))
        assertThat(view.objectKey()).startsWith("media-upload-staging/");
        assertThat(view.uploadUrl()).isEqualTo("https://signed-put");
        // the final key keeps the products namespace — the promotion target
        org.mockito.ArgumentCaptor<MediaAsset> saved =
                org.mockito.ArgumentCaptor.forClass(MediaAsset.class);
        verify(repository).save(saved.capture());
        assertThat(saved.getValue().getObjectKey()).startsWith("products/" + productId + "/");
        assertThat(saved.getValue().getUploadObjectKey()).isEqualTo(view.objectKey());
        verify(repository).lockProductPositionAllocation(productId.toString());
    }

    @Test
    void requestProductUploadRefusesAnErasedProviderAccount() {
        // G3 review round (the erasure-race finding on the product flow):
        // the product's owning provider account gets the same post-lock
        // status gate as the listing flow — an erased owner's product must
        // not accept NEW media, admin requests included.
        // The admin half: getCurrentUserId is consumed by the ownership
        // prelude, but the admin pass returns before findByUserId — the
        // full mockOwner() would leave that stub unconsumed under strict
        // stubs, so stub exactly what this path reads.
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(ownerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);
        when(userLookupPort.findById(providerId)).thenReturn(java.util.Optional.of(
                new com.marketplace.shared.api.UserSummary(providerId, "e@e.test", "Erased",
                        "USER", java.time.Instant.EPOCH, java.time.Instant.EPOCH,
                        java.time.Instant.EPOCH)));

        assertThatThrownBy(() -> service.requestProductUpload(productId, "image/jpeg", 1024L, authentication))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("erased");
        verify(repository, never()).save(any(MediaAsset.class));
        verify(storage, never()).presignUpload(anyString(), anyString(),
                org.mockito.ArgumentMatchers.anyLong());
    }

    @Test
    void requestProductUploadAnswersTheSeamsOwn404ForAnAbsentProduct() {
        when(productLookupPort.getProductInfo(productId))
                .thenThrow(new ResourceNotFoundException("Product", productId));

        assertThatThrownBy(() ->
                service.requestProductUpload(productId, "image/jpeg", 1024L, authentication))
                .isInstanceOf(ResourceNotFoundException.class);
        verify(repository, never()).save(any(MediaAsset.class));
    }

    @Test
    void requestProductUploadRefusesTheNonOwningProvider() {
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(UUID.randomUUID());
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(providerLookupPort.findByUserId(providerId)).thenReturn(Optional.empty());

        assertThatThrownBy(() ->
                service.requestProductUpload(productId, "image/jpeg", 1024L, authentication))
                .isInstanceOf(AccessDeniedException.class);
        verify(repository, never()).save(any(MediaAsset.class));
    }

    @Test
    void listByProductDegradesHonestlyWhenPhotoLess_NoStorageTouch() {
        mockOwner();
        when(repository.findByProductIdAndStatusOrderByPositionAsc(productId, MediaAssetStatus.UPLOADED))
                .thenReturn(List.of());

        assertThat(service.listByProduct(productId, authentication)).isEmpty();
        verify(storage, never()).presignDownload(anyString());
    }

    @Test
    void listByProductPresignsGetsForUploadedAssets() {
        mockOwner();
        MediaAsset asset = MediaAsset.createForProduct(productId, providerId,
                "products/" + productId + "/a.jpg", "image/jpeg", 1024L, 1);
        asset.markUploaded();
        when(repository.findByProductIdAndStatusOrderByPositionAsc(productId, MediaAssetStatus.UPLOADED))
                .thenReturn(List.of(asset));
        when(storage.presignDownload(anyString())).thenReturn("https://signed-get");

        List<MediaService.MediaAssetView> views = service.listByProduct(productId, authentication);

        assertThat(views).hasSize(1);
        assertThat(views.get(0).productId()).isEqualTo(productId);
        assertThat(views.get(0).downloadUrl()).isEqualTo("https://signed-get");
    }
}
