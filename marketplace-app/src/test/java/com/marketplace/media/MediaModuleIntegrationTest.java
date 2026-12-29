package com.marketplace.media;

import test.config.IntegrationContainers;

import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.PostLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ReviewLookupPort;
import com.marketplace.shared.api.ServiceUnavailableException;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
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

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Proves the documented inert state: with no MEDIA_S3_* credentials bound (the
 * default test profile), the module boots cleanly and every media operation
 * answers 503 SU-001 — the capability is off, not broken. This is the same
 * provider-gate semantics as MAIL (SYSTEM.md §15 debt item 3).
 */
@ApplicationModuleTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Import(test.config.ModuleTestConfig.class)
@WithMockUser(roles = "PROVIDER")
class MediaModuleIntegrationTest {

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
     * W1 (§4.4): the review-photo surface resolves the review's author
     * through the reviews port. {@code @ApplicationModuleTest} boots only
     * the media module, so the port's implementation (ReviewsLookupAdapter,
     * in the reviews module) is not part of this context — every
     * cross-module port this test needs is declared as a @MockitoBean above,
     * and this is the one W1 added.
     */
    @MockitoBean
    ReviewLookupPort reviewLookupPort;

    // The A-11-era constructor arm: MediaService resolves the store
    // product (the dictionary membership + the media target validation)
    // through ProductLookupPort — the catalog module's adapter, outside
    // this module slice. The measured context-load failure of 2026-10-09
    // ("required a bean of type 'ProductLookupPort'") closes here — the
    // same cross-module-port convention every field above follows.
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
    @Autowired
    private MediaService mediaService;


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
    void contextLoadsWithoutStorageBeans() {
        // boots green with an empty ObjectProvider<S3MediaStorage> by design
    }

    @Test
    void requestUpload_whenUnconfigured_answers503() {
        assertThatThrownBy(() ->
                mediaService.requestUpload(UUID.randomUUID(), "image/jpeg", 1024L, null))
                .isInstanceOf(ServiceUnavailableException.class)
                .hasMessageContaining("Media storage is not configured");
    }

    @Test
    void listByListing_whenUnconfigured_andNoRows_answersTheHonestEmptyList() {
        // The union of both contracts on the merged chain: the R5 privacy
        // gate rides the public path (the port's lenient stub — the gate is
        // not this round's concern), THEN the 2026-10-01 measured contract:
        // the query runs FIRST and requireStorage only when rows exist — a
        // photo-less public listing's read never touches the channel, so an
        // unconfigured storage degrades to the honest empty gallery instead
        // of failing the whole surface. (The retired unconditional-503 pin
        // was the pre-fix storage-first ordering; the rows-exist 503 is
        // pinned by the security net's seeded-row proof.)
        org.mockito.Mockito.lenient()
                .when(listingPublicStatePort.isPubliclyVisible(org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        assertThat(mediaService.listByListing(UUID.randomUUID(), null)).isEmpty();
    }

    @Test
    void confirmUpload_whenUnconfigured_answers503() {
        assertThatThrownBy(() -> mediaService.confirmUpload(UUID.randomUUID(), null))
                .isInstanceOf(ServiceUnavailableException.class);
    }

    @Test
    void delete_whenUnconfigured_answers503() {
        assertThatThrownBy(() -> mediaService.delete(UUID.randomUUID(), null))
                .isInstanceOf(ServiceUnavailableException.class);
    }
}
