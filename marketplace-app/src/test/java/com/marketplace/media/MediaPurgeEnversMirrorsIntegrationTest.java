package com.marketplace.media;

import test.config.IntegrationContainers;

import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.PostLookupPort;
import com.marketplace.shared.api.ProviderLookupPort;
import com.marketplace.shared.api.ReviewLookupPort;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Import;
import org.springframework.modulith.test.ApplicationModuleTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * G3/833-05 (the 2026-11-28 review, P3 — rulebook B5 "base tables + Envers
 * mirrors"): the media purge family's contract measured on a real database —
 * a completed purge moves the captured rows to the terminal {@code PURGED}
 * state <b>and</b> removes the Envers mirrors of the erased subject in the
 * same transaction that writes PURGED. The reviews adapter's own
 * {@code reviews_aud} scrub and b-4's wholesale {@code users_aud} deletion
 * are the family precedent; leaving the media mirrors behind would retain
 * the erased subject's last revision metadata (object keys, owner id)
 * indefinitely.
 *
 * <p>Row witnesses are created through the repositories so Envers writes the
 * {@code media_assets_aud} / {@code review_media_aud} revisions for real;
 * the storage boundary is the {@code @MockitoBean} (delete succeeds as a
 * no-op at the mocked SDK boundary, the MediaUploadFlowIntegrationTest
 * shape). The regression pin must FAIL on the pre-fix code: the mirrors
 * survived the purge there.</p>
 */
@ApplicationModuleTest
@ActiveProfiles("test")
@Testcontainers(disabledWithoutDocker = true)
@Import(test.config.ModuleTestConfig.class)
class MediaPurgeEnversMirrorsIntegrationTest {

    @Container
    @ServiceConnection
    @SuppressWarnings({"resource", "rawtypes"}) // Lifecycle managed by @Testcontainers; raw type matches the established container pattern.
    static PostgreSQLContainer postgres = IntegrationContainers.postgres();

    @Container
    @ServiceConnection
    @SuppressWarnings("resource") // Lifecycle managed by @Testcontainers; connection details via RedisContainerConnectionDetailsFactory.
    static GenericContainer<?> redis = IntegrationContainers.redis();

    /** The storage boundary — the purge's tier-2 delete succeeds as a no-op here. */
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

    // The module slice's cross-module ports — the MediaUploadFlowIntegration-
    // Test's own @MockitoBean set: the slice boots the media module alone, so
    // every port the module's services resolve from outside arrives mocked.
    @MockitoBean
    CurrentUserProvider currentUserProvider;

    @MockitoBean
    ListingPriceProvider listingPriceProvider;

    @MockitoBean
    com.marketplace.shared.api.ListingPublicStatePort listingPublicStatePort;

    @MockitoBean
    ProviderLookupPort providerLookupPort;

    @MockitoBean
    ReviewLookupPort reviewLookupPort;

    @MockitoBean
    com.marketplace.shared.api.ProductLookupPort productLookupPort;

    @MockitoBean
    PostLookupPort postLookupPort;

    /** The async thumbnail listener stays a mock — no AFTER_COMMIT races with this test's rows. */
    @MockitoBean
    MediaThumbnailListener thumbnailListener;

    @Autowired
    private com.marketplace.media.spi.MediaPurgeAdapter mediaPurgeAdapter;

    @Autowired
    private MediaAssetRepository mediaAssetRepository;

    @Autowired
    private ReviewMediaRepository reviewMediaRepository;

    @Autowired
    private JdbcTemplate jdbcTemplate;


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
    void aCompletedPurgeRemovesTheEnversMirrorsWithTheTerminalState() {
        UUID ownerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        UUID reviewId = UUID.randomUUID();

        // Seeded through the repositories so Envers writes the mirrors for
        // real (the entity path, not hand-seeded audit rows).
        MediaAsset asset = mediaAssetRepository.save(MediaAsset.create(
                listingId, ownerId,
                "listings/" + listingId + "/mirrors.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 128L, 1));
        ReviewMedia reviewMedia = reviewMediaRepository.save(ReviewMedia.create(
                reviewId, ownerId,
                "reviews/" + reviewId + "/mirrors.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 64L, 1));

        // R-nitpick (CodeRabbit full review 2026-11-30T18:45Z, round 4): the
        // CONTROL rows — a DIFFERENT owner's asset and review media. Without
        // them the mirror assertions below could not distinguish an
        // owner-scoped erasure (the erasure path's own contract) from a
        // wholesale table wipe: both readings agree when only one owner's
        // rows exist. The other owner's rows and mirrors must survive the
        // purge untouched.
        UUID otherOwnerId = UUID.randomUUID();
        UUID otherListingId = UUID.randomUUID();
        UUID otherReviewId = UUID.randomUUID();
        MediaAsset otherOwnerAsset = mediaAssetRepository.save(MediaAsset.create(
                otherListingId, otherOwnerId,
                "listings/" + otherListingId + "/mirrors.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 96L, 1));
        ReviewMedia otherOwnerReviewMedia = reviewMediaRepository.save(ReviewMedia.create(
                otherReviewId, otherOwnerId,
                "reviews/" + otherReviewId + "/mirrors.jpg",
                "media-upload-staging/" + UUID.randomUUID(),
                "image/jpeg", 48L, 1));

        // The witnesses: both mirrors exist before the purge.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM media_assets_aud WHERE provider_id = ?",
                Integer.class, ownerId))
                .as("the seeded asset's Envers mirror exists before the purge")
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM review_media_aud WHERE uploader_id = ?",
                Integer.class, ownerId))
                .as("the seeded review-media's Envers mirror exists before the purge")
                .isEqualTo(1);
        // The control witnesses exist before the purge too.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM media_assets_aud WHERE provider_id = ?",
                Integer.class, otherOwnerId))
                .as("the OTHER owner's asset Envers mirror exists before the purge")
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM review_media_aud WHERE uploader_id = ?",
                Integer.class, otherOwnerId))
                .as("the OTHER owner's review-media Envers mirror exists before the purge")
                .isEqualTo(1);
        Long assetVersionBefore = jdbcTemplate.queryForObject(
                "SELECT version FROM media_assets WHERE id = ?", Long.class, asset.getId());

        int purgedRows = mediaPurgeAdapter.purgeAuthoredTexts(ownerId);

        // The terminal state + the purge count — the FAMILY contract
        // (CommunityContentPurgeAdapter's own law): the adapter reports the
        // affected base rows AND their Envers mirror rows. Both seeded rows
        // carry exactly one revision each (the seeding save — the pre-purge
        // witnesses above assert one mirror row per row), so the combined
        // total is base 2 + mirrors 2 = 4.
        assertThat(purgedRows)
                .as("the purge reports both captured rows plus their Envers mirrors")
                .isEqualTo(4);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_assets WHERE id = ?", String.class, asset.getId()))
                .as("the asset reached the terminal PURGED state")
                .isEqualTo("PURGED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM review_media WHERE id = ?", String.class, reviewMedia.getId()))
                .as("the review media reached the terminal PURGED state")
                .isEqualTo("PURGED");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT version FROM media_assets WHERE id = ?", Long.class, asset.getId()))
                .as("rulebook B5: the purge statements advance the row version — PURGE_PENDING "
                        + "then PURGED are two transitions, so the row advanced twice")
                .isEqualTo(assetVersionBefore + 2);

        // The 833-05 law itself: the mirrors left with the terminal state.
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM media_assets_aud WHERE provider_id = ?",
                Integer.class, ownerId))
                .as("the erased subject's media_assets_aud mirror left with the PURGED state")
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM review_media_aud WHERE uploader_id = ?",
                Integer.class, ownerId))
                .as("the erased subject's review_media_aud mirror left with the PURGED state")
                .isZero();

        // The control verdicts (R-nitpick): the OTHER owner's rows, status,
        // and mirrors all survive — the erasure is OWNER-SCOPED, not a
        // wholesale table wipe (the two readings the single-owner seeding
        // could not tell apart).
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM media_assets_aud WHERE provider_id = ?",
                Integer.class, otherOwnerId))
                .as("the OTHER owner's media_assets_aud mirror survives the target owner's purge")
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM review_media_aud WHERE uploader_id = ?",
                Integer.class, otherOwnerId))
                .as("the OTHER owner's review_media_aud mirror survives the target owner's purge")
                .isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM media_assets WHERE id = ?", String.class, otherOwnerAsset.getId()))
                .as("the OTHER owner's asset stays PENDING_UPLOAD (its initial state) — owner-scoped erasure")
                .isEqualTo("PENDING_UPLOAD");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT status FROM review_media WHERE id = ?", String.class, otherOwnerReviewMedia.getId()))
                .as("the OTHER owner's review media stays PENDING_UPLOAD (its initial state) — owner-scoped erasure")
                .isEqualTo("PENDING_UPLOAD");
    }
}
