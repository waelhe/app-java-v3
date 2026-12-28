package com.marketplace.media;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.HeadObjectResponse;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningRequest;
import software.amazon.awssdk.services.s3.model.GetBucketVersioningResponse;
import software.amazon.awssdk.services.s3.model.BucketVersioningStatus;
import software.amazon.awssdk.services.s3.presigner.S3Presigner;

import java.net.URI;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Verifies the S3-compatible channel with a REAL presigner against a fake
 * endpoint — official R2 documentation: "Presigned URLs are generated
 * server-side with no communication with R2", so signing is pure local
 * computation and needs no network. The HeadObject verification path uses a
 * mocked client.
 */
@ExtendWith(MockitoExtension.class)
class S3MediaStorageTest {

    private static final String ENDPOINT = "https://storage.example.local";
    private static final String BUCKET = "media-bucket";

    private S3Presigner realPresigner() {
        return S3Presigner.builder()
                .region(Region.of("auto"))
                .endpointOverride(URI.create(ENDPOINT))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create("test-access", "test-secret")))
                .serviceConfiguration(software.amazon.awssdk.services.s3.S3Configuration.builder()
                        .pathStyleAccessEnabled(true)
                        .build())
                .build();
    }

    /**
     * D.4: a defaults-registry breaker (100-call window, 50% threshold) — it
     * can never open inside these signing/verification tests, so the storage's
     * new isolation seam rides fully inert exactly as it does in the passing
     * paths of production. The OPEN-state behavior has its own dedicated
     * {@code S3MediaStorageIsolationTest}.
     */
    private static CircuitBreaker neverOpens() {
        return CircuitBreakerRegistry.ofDefaults().circuitBreaker("mediaStorage");
    }

    @Mock
    private S3Client client;

    private void givenUnversionedBucket() {
        when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                .thenReturn(GetBucketVersioningResponse.builder().build());
    }

    private void givenSuccessfulDeleteObjects() {
        when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());
    }


    @Test
    void presignUpload_signsKeyContentTypeAndExpiry() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String url = storage.presignUpload("listings/abc/photo.jpg", "image/jpeg", 2048L);

            assertTrue(url.startsWith(ENDPOINT + "/" + BUCKET + "/listings/abc/photo.jpg"),
                    "URL must address the exact object: " + url);
            assertTrue(url.contains("X-Amz-Algorithm=AWS4-HMAC-SHA256"), "SigV4 must be used");
            assertTrue(url.contains("X-Amz-SignedHeaders="), "signed headers must be present");
            assertTrue(url.contains("X-Amz-Expires=900"), "15 minutes = 900 seconds");
            assertTrue(url.contains("X-Amz-Signature="), "URL carries the signature");
        }
    }

    /**
     * F-004: the declared size must ride the SIGNATURE — the storage-side
     * size gate. Measured on the project's own SDK line (2.57.3): the
     * contentLength set on the PutObjectRequest enters X-Amz-SignedHeaders,
     * so a PUT whose Content-Length differs from the declared size breaks
     * the signature and the storage rejects the bytes themselves — the
     * bucket never pays for the oversized body the request edge never saw.
     */
    @Test
    void presignUpload_bindsTheDeclaredSizeIntoTheSignature() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String url = storage.presignUpload("listings/abc/photo.jpg", "image/jpeg", 2048L);

            assertTrue(url.contains("X-Amz-SignedHeaders=content-length%3Bcontent-type%3Bhost"),
                    "the signed headers must carry content-length alongside content-type and host: " + url);
        }
    }

    @Test
    void presignDownload_addressesSameObjectForGet() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String url = storage.presignDownload("listings/abc/photo.jpg");

            assertTrue(url.startsWith(ENDPOINT + "/" + BUCKET + "/listings/abc/photo.jpg"));
            assertTrue(url.contains("X-Amz-Algorithm=AWS4-HMAC-SHA256"));
        }
    }

    @Test
    void verifyUploaded_trueWhenTypeAndSizeMatch() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .build());

            assertTrue(storage.verifyUploaded("k", "image/jpeg", 2048L));
        }
    }

    @Test
    void verifyUploaded_falseWhenSizeMismatches() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(999L)
                            .contentType("image/jpeg")
                            .build());

            assertFalse(storage.verifyUploaded("k", "image/jpeg", 2048L));
        }
    }

    @Test
    void verifyUploaded_falseWhenTypeMismatches() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("application/octet-stream")
                            .build());

            assertFalse(storage.verifyUploaded("k", "image/jpeg", 2048L));
        }
    }

    @Test
    void verifyUploaded_falseWhenObjectMissingOrUnreachable() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenThrow(new RuntimeException("NoSuchKey"));

            assertFalse(storage.verifyUploaded("k", "image/jpeg", 2048L));
        }
    }

    @Test
    void deleteObject_delegatesToTheClient() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());

            storage.deleteObject("listings/abc/photo.jpg");

            verify(client).deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class));
        }
    }

    @Test
    void copyVerifiedObjectPinsTheSourceEtagThatWasChecked() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .eTag("verified-etag")
                            .build());

            storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                    "image/jpeg", 2048L);

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.CopyObjectRequest.class);
            verify(client).copyObject(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getValue().copySourceIfMatch())
                    .isEqualTo("verified-etag");
        }
    }

    @Test
    void copyVerifiedObjectPropagatesStorageOutagesInsteadOfBadRequest() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(503).message("SlowDown").build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .hasMessageContaining("SlowDown");
            verify(client, org.mockito.Mockito.never()).copyObject(any(
                    software.amazon.awssdk.services.s3.model.CopyObjectRequest.class));
        }
    }

    @Test
    void copyVerifiedObjectMapsSourcePreconditionFailureToConflict() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .eTag("verified-etag")
                            .build());
            when(client.copyObject(any(software.amazon.awssdk.services.s3.model.CopyObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(412).message("PreconditionFailed").build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(com.marketplace.shared.api.ConflictException.class);
        }
    }

    @Test
    void copyVerifiedObjectMapsDestinationLockToOperationalFailureNotClientConflict() {
        // R-11 (CodeRabbit round 8, 2026-12-01T06:14:18Z — the seventh finding):
        // R2 answers a bucket-lock-protected DESTINATION key with 409
        // ObjectLockedByBucketPolicy instead of 412 PreconditionFailed
        // (developers.cloudflare.com/r2/api/s3/conditional-operations). A
        // destination retention cannot be cured by re-uploading the source,
        // so the 409 must propagate as an operational failure — NEVER the
        // "upload again" ConflictException (which the 412 branch keeps).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .eTag("verified-etag")
                            .build());
            when(client.copyObject(any(software.amazon.awssdk.services.s3.model.CopyObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(409).message("ObjectLockedByBucketPolicy").build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .isNotInstanceOf(com.marketplace.shared.api.ConflictException.class);
        }
    }

    @Test
    void copyVerifiedObjectMapsAVanishedSourceNoSuchKeyToTheUnavailableUpload400() {
        // Round 9 (2026-12-01, the 7ygE finding): the lifecycle rule can remove
        // the staged source AFTER the successful HEAD and BEFORE the copy — R2
        // answers CopyObject with 404 NoSuchKey. The client-facing condition is
        // the SAME one the HEAD branch classifies (the source vanished), so it
        // answers the same "no longer available" 400, never a raw 500-family
        // S3Exception. The errorCode carries the distinction: NoSuchBucket
        // (also 404) stays an operational failure.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .eTag("verified-etag")
                            .build());
            when(client.copyObject(any(software.amazon.awssdk.services.s3.model.CopyObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(404)
                            .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                                    .errorCode("NoSuchKey")
                                    .errorMessage("The specified key does not exist.")
                                    .build())
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(com.marketplace.shared.api.BadRequestException.class)
                    .hasMessageContaining("no longer available");
        }
    }

    @Test
    void copyVerifiedObjectKeepsNoSuchBucketAndBareStorage404sOperational() {
        // The other 404 family members are NOT the vanished-source case: a
        // missing bucket is an operational failure (and a bare 404 without
        // the NoSuchKey errorCode — e.g. an access-denied masking — never
        // becomes a client 400 either).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(2048L)
                            .contentType("image/jpeg")
                            .eTag("verified-etag")
                            .build());
            when(client.copyObject(any(software.amazon.awssdk.services.s3.model.CopyObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(404)
                            .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                                    .errorCode("NoSuchBucket")
                                    .errorMessage("The specified bucket does not exist.")
                                    .build())
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .isNotInstanceOf(com.marketplace.shared.api.BadRequestException.class);
        }
    }

    @Test
    void copyVerifiedObjectRejectsAChangedSourceBeforeCopy() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.headObject(any(software.amazon.awssdk.services.s3.model.HeadObjectRequest.class)))
                    .thenReturn(HeadObjectResponse.builder()
                            .contentLength(999L)
                            .contentType("image/jpeg")
                            .eTag("changed")
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                    storage.copyVerifiedObject("media-upload-staging/random", "listings/abc/photo.jpg",
                            "image/jpeg", 2048L))
                    .isInstanceOf(com.marketplace.shared.api.BadRequestException.class);
            verify(client, org.mockito.Mockito.never()).copyObject(any(
                    software.amazon.awssdk.services.s3.model.CopyObjectRequest.class));
        }
    }

    @Test
    void g3_versionedErasureInstallsTheDeleteMarkerFirstAndRemovesItOnlyAfterAllVersions() {
        // Round 12 (CodeRabbit 2026-12-01T17:10:08Z — the Ly-M finding, Major):
        // a partial delete (the current v2 gone, the older v1 held) would
        // REPUBLISH v1 through still-live un-versioned presigned GET links.
        // The fix installs a delete marker FIRST (blocking un-versioned reads
        // for the whole erasure window), batches the data versions WITHOUT
        // the fresh marker, and removes the marker LAST by its own versionId.
        // InOrder pins the wire sequence: deleteObject (marker install) →
        // deleteObjects (the data versions, marker EXCLUDED) → deleteObjects
        // (the marker's own versionId).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            String key = "listings/1/protected.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                            .deleteMarker(true).versionId("fresh-marker").build());
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v2").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v1").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("fresh-marker").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of(key));

            var order = org.mockito.Mockito.inOrder(client);
            order.verify(client).deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class));
            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            order.verify(client, org.mockito.Mockito.times(2))
                    .deleteObjects(captor.capture());
            // batch 1 = the data versions ONLY (v1, v2) — the fresh marker
            // excluded; batch 2 = the fresh marker's own versionId, LAST.
            var firstBatch = captor.getAllValues().get(0).delete().objects();
            org.assertj.core.api.Assertions.assertThat(firstBatch)
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::versionId)
                    .containsExactlyInAnyOrder("v1", "v2")
                    .doesNotContain("fresh-marker");
            var secondBatch = captor.getAllValues().get(1).delete().objects();
            org.assertj.core.api.Assertions.assertThat(secondBatch)
                    .singleElement()
                    .satisfies(id -> {
                        org.assertj.core.api.Assertions.assertThat(id.key()).isEqualTo(key);
                        org.assertj.core.api.Assertions.assertThat(id.versionId()).isEqualTo("fresh-marker");
                    });
        }
    }

    @Test
    void g3_aFailedVersionedErasureKeepsTheFreshMarkerInstalled() {
        // Round 12 (Ly-M), the failure leg: the data-version delete fails
        // after its three attempts — the fresh marker must STAY installed
        // (never deleted by this attempt), keeping the un-versioned GET
        // surface blocked while versions remain; the failure re-raises and
        // the rows stay PURGE_PENDING for the resubmission sweep.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            String key = "listings/1/held.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                            .deleteMarker(true).versionId("fresh-marker").build());
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v1-locked").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("fresh-marker").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                            .errors(java.util.List.of(software.amazon.awssdk.services.s3.model.S3Error.builder()
                                    .key(key).versionId("v1-locked")
                                    .code("AccessDenied").message("Object retention prevents deletion").build()))
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of(key)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("v1-locked");
            // Every DeleteObjects call is a RETRY of the failed data batch
            // (the per-batch retry loop issues it three times) — each carries
            // the locked data version. The fresh marker's own removal NEVER
            // issued: no request carries the marker alone (a marker-only
            // request is exactly what the last-removal step would send).
            var retries = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(3))
                    .deleteObjects(retries.capture());
            org.assertj.core.api.Assertions.assertThat(retries.getAllValues())
                    .allSatisfy(request -> org.assertj.core.api.Assertions
                            .assertThat(request.delete().objects())
                            .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::versionId)
                            .contains("v1-locked"));
        }
    }

    @Test
    void g3_versionIdDeleteWhoseAnswerCarriesDeleteMarkerTrueIsALegitimateSuccess() {
        // Round 11 (CodeRabbit 2026-12-01T15:30:50Z — the IikY finding, a
        // regression of my own round-9 guard): AWS's DeletedObject.deleteMarker
        // reports that the DELETED VERSION WAS ITSELF a delete marker — a
        // versionId delete whose answer carries deleteMarker=true is a
        // legitimate, successful explicit-version removal. The pre-fix guard
        // rejected EVERY deleteMarker=true answer regardless of the request
        // shape: it threw AFTER S3 actually deleted the version, kept the rows
        // retryable forever on a false failure, and surfaced a misleading
        // message. The guard now trips ONLY when the matching request
        // identifier carries NO versionId (the key-only delete that CREATED a
        // marker).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key("listings/1/marked.jpg").versionId("the-marker-version").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
                        var identifier = request.delete().objects().get(0);
                        if ("the-marker-version".equals(identifier.versionId())) {
                            return software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                                    .deleted(java.util.List.of(software.amazon.awssdk.services.s3.model.DeletedObject
                                            .builder().key(identifier.key()).versionId(identifier.versionId())
                                            .deleteMarker(true).build()))
                                    .build();
                        }
                        return software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build();
                    });

            // The successful path: NO exception — S3 deleted the version, the
            // erasure proceeds.
            storage.deleteObjects(java.util.List.of("listings/1/marked.jpg"));
            verify(client, org.mockito.Mockito.times(2))
                    .deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
        }
    }

    @Test
    void g3_unversionedDeleteThatCreatesADeleteMarkerFailsClosedInsteadOfRecordingPurged() {
        // Round 9 (2026-12-01, the 7ygI finding): a KEY-ONLY delete on a bucket
        // that BECAME versioned between the capability read and the delete
        // (AWS: a newly enabled versioning state propagates for up to 15
        // minutes) answers deleteMarker=true on the deleted entry — the
        // request only added a marker and the earlier data version remains
        // retrievable as a noncurrent version. Recording PURGED on that answer
        // would strand stored data behind a terminal row, so the marker FAILS
        // CLOSED: the erasure stays PURGE_PENDING and the resubmission sweep
        // retries on a status read that now answers ENABLED, enumerating and
        // deleting every version.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                            .deleted(java.util.List.of(software.amazon.awssdk.services.s3.model.DeletedObject
                                    .builder()
                                    .key("listings/1/a.jpg")
                                    .deleteMarker(true)
                                    .build()))
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of("listings/1/a.jpg")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("delete marker")
                    .hasMessageContaining("PURGE_PENDING");
        }
    }

    @Test
    void g3_unversionedDeleteWithoutMarkersStaysTheDocumentedSuccessPath() {
        // The inert side of the same check: an unversioned-bucket delete whose
        // deleted entries carry no deleteMarker (or false/null — the R2 shape)
        // stays the plain success path, and a deleteMarker=null entry never
        // trips the guard.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                            .deleted(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.DeletedObject.builder()
                                            .key("listings/1/a.jpg")
                                            .deleteMarker(Boolean.FALSE)
                                            .build(),
                                    software.amazon.awssdk.services.s3.model.DeletedObject.builder()
                                            .key("listings/1/b.jpg")
                                            .build()))
                            .build());

            storage.deleteObjects(java.util.List.of("listings/1/a.jpg", "listings/1/b.jpg"));
            verify(client).deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
        }
    }

    @Test
    void g3_deleteObjects_sendsTheExactKnownKeysInOneBatchCall() {
        // G3 (owner-gate batch 6a — the erasure flow's storage leg): the
        // documented batch API carries the purge's KNOWN keys in ONE wire
        // call — the request holds exactly the collected originals and
        // thumbnails, nothing else.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            givenSuccessfulDeleteObjects();

            storage.deleteObjects(java.util.List.of("listings/1/a.jpg", "listings/1/a.jpg/thumb",
                    "posts/2/b.jpg", "review-media/3/c.jpg"));

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client).deleteObjects(captor.capture());
            var request = captor.getValue();
            org.assertj.core.api.Assertions.assertThat(request.bucket()).isEqualTo(BUCKET);
            org.assertj.core.api.Assertions.assertThat(request.delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::key)
                    .containsExactlyInAnyOrder("listings/1/a.jpg", "listings/1/a.jpg/thumb",
                            "posts/2/b.jpg", "review-media/3/c.jpg");
        }
    }

    @Test
    void g3_deleteObjects_emptyOrNullInputIsTheHonestNoOp() {
        // A subject with no media (or an already-purged re-run) never issues
        // a wire call.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());

            storage.deleteObjects(java.util.List.of());
            storage.deleteObjects(null);

            verify(client, org.mockito.Mockito.never())
                    .deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
        }
    }

    // ---- F-833-1 (the 2026-11-14 adversarial behavioral review, P2) ----

    @Test
    void f833_1_moreThanAThousandKeysSplitsIntoBoundedBatches() {
        // The service's documented ceiling is 1,000 keys per DeleteObjects
        // call — the pre-fix single request exceeded it and was rejected
        // WHOLE, so a subject holding 1,500 media objects never lost a
        // single byte in the tier-2 destruction while the purge logged
        // completion. The fix splits into consecutive bounded batches.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            givenSuccessfulDeleteObjects();

            java.util.List<String> keys = new java.util.ArrayList<>(1_500);
            for (int i = 0; i < 1_500; i++) {
                keys.add("listings/" + i + "/photo.jpg");
            }
            storage.deleteObjects(keys);

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            var requests = captor.getAllValues();
            org.assertj.core.api.Assertions.assertThat(requests)
                    .as("1,500 keys split into exactly two bounded batches")
                    .hasSize(2);
            org.assertj.core.api.Assertions.assertThat(requests.get(0).delete().objects())
                    .as("the first batch carries the service ceiling exactly")
                    .hasSize(1_000);
            org.assertj.core.api.Assertions.assertThat(requests.get(1).delete().objects())
                    .as("the second batch carries the remainder")
                    .hasSize(500);
            org.assertj.core.api.Assertions.assertThat(requests.get(0).delete().objects().get(0).key())
                    .as("the batch order preserves the collected order")
                    .isEqualTo("listings/0/photo.jpg");
            org.assertj.core.api.Assertions.assertThat(requests.get(1).delete().objects().get(499).key())
                    .isEqualTo("listings/1499/photo.jpg");
        }
    }

    @Test
    void f833_1_exactlyTheCeilingStaysOneBatchAndDuplicatesAreDeduped() {
        // Exactly 1,000 keys ride ONE call (the ceiling is inclusive), and a
        // key collected twice (an original re-listed under the same object
        // key) is deduped first — the service rejects a request holding the
        // same key twice. R-nitpick-2 (CodeRabbit full review 2026-11-30T23:12Z,
        // round 7): the input now holds 1,000 UNIQUE keys after the dedup
        // (999 + the added posts/999 + the duplicated first), so the single
        // call is pinned at the FULL ceiling with the duplicate gone — the
        // 1,001-unique-keys test below keeps proving the second batch's
        // start.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            givenSuccessfulDeleteObjects();

            java.util.List<String> thousand = new java.util.ArrayList<>(1_000);
            for (int i = 0; i < 999; i++) {
                thousand.add("posts/" + i + "/img.jpg");
            }
            thousand.add("posts/999/img.jpg"); // the 1,000th unique key
            thousand.add("posts/0/img.jpg"); // a duplicate of the first
            storage.deleteObjects(thousand);

            verify(client, org.mockito.Mockito.times(1))
                    .deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getValue().delete().objects())
                    .as("the duplicate never reaches the wire and the full 1,000-key "
                            + "ceiling rides exactly one call")
                    .hasSize(1_000);
        }
    }

    // ---- F-833-7 (the 2026-11-28 review, P3 — the split-boundary law) ----

    @Test
    void f833_7_theSmallestSplittingCountSplitsExactlyAtTheCeiling() {
        // 1,001 keys is the smallest count past the 1,000-per-request
        // ceiling: exactly two requests, 1,000 + 1 — the split boundary the
        // 1,500-key test leaves unpinned (an off-by-one in the chunk loop
        // would split at 999 + 2 or send 1,001 in one request).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            givenSuccessfulDeleteObjects();

            java.util.List<String> keys = new java.util.ArrayList<>(1_001);
            for (int i = 0; i < 1_001; i++) {
                keys.add("listings/" + i + "/photo.jpg");
            }
            storage.deleteObjects(keys);

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            var requests = captor.getAllValues();
            org.assertj.core.api.Assertions.assertThat(requests)
                    .as("the smallest splitting count rides exactly two requests")
                    .hasSize(2);
            org.assertj.core.api.Assertions.assertThat(requests.get(0).delete().objects())
                    .as("the first request carries the ceiling exactly")
                    .hasSize(1_000);
            org.assertj.core.api.Assertions.assertThat(requests.get(1).delete().objects())
                    .as("the second request carries exactly the remainder")
                    .hasSize(1);
            org.assertj.core.api.Assertions.assertThat(requests.get(1).delete().objects().get(0).key())
                    .as("the remainder is the collected order's 1,001st key")
                    .isEqualTo("listings/1000/photo.jpg");
        }
    }

    @Test
    void f833_7_versionedIdentifiersSplitAtTheCeilingToo() {
        // The versioned leg accumulates identifiers ACROSS keys (one
        // version per key here): 1,001 keys × 1 version = 1,001
        // identifiers — flushed at exactly 1,000 with the tail riding its
        // own request, every identifier addressed by versionId.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = (software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest)
                                invocation.getArgument(0);
                        return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                .versions(java.util.List.of(
                                        software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                .key(request.prefix()).versionId("only").build()))
                                .build();
                    });
            givenSuccessfulDeleteObjects();

            java.util.List<String> keys = new java.util.ArrayList<>(1_001);
            for (int i = 0; i < 1_001; i++) {
                keys.add("listings/" + i + "/photo.jpg");
            }
            storage.deleteObjects(keys);

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(8)).deleteObjects(captor.capture());
            var requests = captor.getAllValues();
            org.assertj.core.api.Assertions.assertThat(requests).hasSize(8);
            // The lock layer bounds a group to 256 keys. Each group issues
            // one data-version batch then removes only that group's markers.
            org.assertj.core.api.Assertions.assertThat(requests.stream()
                    .map(request -> request.delete().objects().size()).toList())
                    .containsExactly(256, 256, 256, 256, 256, 256, 233, 233);
            for (int group = 0; group < 4; group++) {
                var dataRequest = requests.get(group * 2);
                var markerRequest = requests.get(group * 2 + 1);
                org.assertj.core.api.Assertions.assertThat(dataRequest.delete().objects())
                        .as("every data identifier in group " + group + " is version-addressed")
                        .allSatisfy(item -> org.assertj.core.api.Assertions
                                .assertThat(item.versionId()).isEqualTo("only"));
                org.assertj.core.api.Assertions.assertThat(markerRequest.delete().objects())
                        .as("group " + group + " removes only its own fresh markers")
                        .allSatisfy(item -> org.assertj.core.api.Assertions
                                .assertThat(item.versionId()).startsWith("fresh-"));
            }
        }
    }

    @Test
    void f833_1_perKeyPartialFailuresRetryOnlyTheFailedKeys() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                            .errors(java.util.List.of(software.amazon.awssdk.services.s3.model.S3Error.builder()
                                    .key("listings/1/a.jpg").code("SlowDown").message("retry").build()))
                            .build())
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of("listings/1/a.jpg", "listings/1/b.jpg"));

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(0).delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::key)
                    .containsExactly("listings/1/a.jpg", "listings/1/b.jpg");
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(1).delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::key)
                    .containsExactly("listings/1/a.jpg");
        }
    }

    @Test
    void f833_1_aFailedBatchRetriesThenStillAttemptsIndependentBatches() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            givenUnversionedBucket();

            java.util.List<String> keys = new java.util.ArrayList<>(1_500);
            for (int i = 0; i < 1_500; i++) {
                keys.add("review-media/" + i + "/c.jpg");
            }
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenThrow(new RuntimeException("first batch wire failure"))
                    .thenThrow(new RuntimeException("first batch retry failure"))
                    .thenThrow(new RuntimeException("first batch final failure"))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> storage.deleteObjects(keys))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("first batch final failure");

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(4)).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(3).delete().objects())
                    .as("the independent second batch is still attempted")
                    .hasSize(500);
        }
    }

    @Test
    void g3_enabledVersioningDeletesEveryObjectVersionAndDeleteMarkerByVersionId() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String key = "listings/1/a.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v1").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v2").build()))
                            .deleteMarkers(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.DeleteMarkerEntry.builder()
                                            .key(key).versionId("marker-1").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of(key));

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(0).delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::versionId)
                    .containsExactly("v1", "v2", "marker-1");
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(0).delete().objects())
                    .allSatisfy(item -> org.assertj.core.api.Assertions.assertThat(item.key()).isEqualTo(key));
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(1).delete().objects())
                    .singleElement().satisfies(item -> {
                        org.assertj.core.api.Assertions.assertThat(item.key()).isEqualTo(key);
                        org.assertj.core.api.Assertions.assertThat(item.versionId()).isEqualTo("fresh-" + key);
                    });
        }
    }

    @Test
    void g3_suspendedVersioningDeletesNullAndHistoricalVersionsAndMarkers() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String key = "posts/2/b.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.SUSPENDED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("null").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("older-enabled-version").build()))
                            .deleteMarkers(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.DeleteMarkerEntry.builder()
                                            .key(key).versionId("marker-older").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of(key));

            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(0).delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::versionId)
                    .containsExactly("null", "older-enabled-version", "marker-older");
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(1).delete().objects())
                    .singleElement().satisfies(item -> {
                        org.assertj.core.api.Assertions.assertThat(item.key()).isEqualTo(key);
                        org.assertj.core.api.Assertions.assertThat(item.versionId()).isEqualTo("fresh-" + key);
                    });
        }
    }

    @Test
    void g3_versionListingPaginatesAndFiltersPrefixSiblings() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String key = "reviews/abc";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .isTruncated(true).nextKeyMarker(key).nextVersionIdMarker("v1")
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("v1").build(),
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key + "-sibling").versionId("do-not-delete").build()))
                            .build(),
                            software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                    .isTruncated(false)
                                    .versions(java.util.List.of(
                                            software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                    .key(key).versionId("v2").build()))
                                    .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of(key));

            // Nitpick (the full review 2026-11-28): the pagination mock answers
            // the second page regardless of the request's markers, so the
            // truncation-continuation contract needs the markers asserted, not
            // just the call count — a regression that re-reads page one instead
            // of following the markers would otherwise stay green.
            var listingCaptor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class);
            verify(client, org.mockito.Mockito.times(2))
                    .listObjectVersions(listingCaptor.capture());
            org.assertj.core.api.Assertions.assertThat(listingCaptor.getAllValues().get(0).keyMarker()).isNull();
            org.assertj.core.api.Assertions.assertThat(listingCaptor.getAllValues().get(0).versionIdMarker()).isNull();
            org.assertj.core.api.Assertions.assertThat(listingCaptor.getAllValues().get(1).keyMarker()).isEqualTo(key);
            org.assertj.core.api.Assertions.assertThat(listingCaptor.getAllValues().get(1).versionIdMarker())
                    .isEqualTo("v1");
            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(0).delete().objects())
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::versionId)
                    .containsExactly("v1", "v2");
            org.assertj.core.api.Assertions.assertThat(captor.getAllValues().get(1).delete().objects())
                    .singleElement().satisfies(item ->
                            org.assertj.core.api.Assertions.assertThat(item.versionId()).isEqualTo("fresh-" + key));
        }
    }

    @Test
    void g3_r2UsesItsDocumentedUnversionedDeletePathWithoutUnsupportedVersionApis() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens(), true);
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            storage.deleteObjects(java.util.List.of("listings/1/r2.jpg"));

            verify(client, org.mockito.Mockito.never())
                    .getBucketVersioning(any(GetBucketVersioningRequest.class));
            verify(client, org.mockito.Mockito.never())
                    .listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class));
            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client).deleteObjects(captor.capture());
            org.assertj.core.api.Assertions.assertThat(captor.getValue().delete().objects())
                    .singleElement()
                    .satisfies(item -> {
                        org.assertj.core.api.Assertions.assertThat(item.key()).isEqualTo("listings/1/r2.jpg");
                        org.assertj.core.api.Assertions.assertThat(item.versionId()).isNull();
                    });
        }
    }

    @Test
    void g3_permissionDeniedCapabilityReadAnswersS3CapabilityException_neverTheBreakerCountedS3Exception() {
        // Round 10 (CodeRabbit 2026-12-01T13:03:40Z): a 401/403 on the
        // GetBucketVersioning capability read is the storage identity's
        // missing-REQUIRED-permission configuration debt — the reclassification
        // to S3CapabilityException happens INSIDE the decorated supplier (the
        // mediaStorage ignore-exceptions list carries the type, pinned by
        // MediaStorageResilienceFilesTest), so the shared breaker the upload
        // confirmations ride never counts it. The erasure itself still FAILS
        // CLOSED — the exception propagates.
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(403).message("AccessDenied")
                            .awsErrorDetails(software.amazon.awssdk.awscore.exception.AwsErrorDetails.builder()
                                    .errorCode("AccessDenied")
                                    .errorMessage("Access Denied")
                                    .build())
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of("listings/1/perm.jpg")))
                    .isInstanceOf(S3CapabilityException.class)
                    .hasMessageContaining("GetBucketVersioning")
                    .hasCauseInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class);
            verify(client, org.mockito.Mockito.never())
                    .listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class));
        }
    }

    @Test
    void g3_otherStorageFailuresOnTheCapabilityReadStillAnswerTheRawS3Exception() {
        // The isolation is NARROW: a 5xx/429 on the same read is a real channel
        // answer and keeps counting toward the breaker (propagates as the raw
        // S3Exception the breaker records).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(503).message("ServiceUnavailable")
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of("listings/1/outage.jpg")))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .isNotInstanceOf(S3CapabilityException.class);
        }
    }

    @Test
    void g3_unknownSdkVersioningStatusFailsClosedWithoutKeyOnlyDelete() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.UNKNOWN_TO_SDK_VERSION).build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of("listings/1/future-version-status.jpg")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("refusing key-only erasure");

            verify(client, org.mockito.Mockito.never())
                    .deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
            verify(client, org.mockito.Mockito.never())
                    .listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class));
        }
    }

    @Test
    void g3_versionedObjectLockFailuresPropagateWithoutGovernanceBypass() {
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());
            String key = "listings/locked.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                            .versions(java.util.List.of(
                                    software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                            .key(key).versionId("locked-version").build()))
                            .build());
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder()
                            .errors(java.util.List.of(software.amazon.awssdk.services.s3.model.S3Error.builder()
                                    .key(key).versionId("locked-version")
                                    .code("AccessDenied").message("Object retention prevents deletion").build()))
                            .build());

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> storage.deleteObjects(java.util.List.of(key)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("AccessDenied")
                    .hasMessageContaining("locked-version");
            // The review round on 32a6ddd6: Object Lock is never bypassed —
            // none of the three attempts may carry
            // bypassGovernanceRetention=true (the mock answers AccessDenied
            // for ANY request, so only this assertion pins the flag).
            var attempts = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(3))
                    .deleteObjects(attempts.capture());
            org.assertj.core.api.Assertions.assertThat(attempts.getAllValues())
                    .as("Object Lock is never bypassed across the three attempts")
                    .allSatisfy(request -> org.assertj.core.api.Assertions
                            .assertThat(request.bypassGovernanceRetention())
                            .isNotEqualTo(Boolean.TRUE));
        }
    }

    @Test
    void r4_aFailingKeyListingStillRunsTheIndependentKeysBatchesThenReRaises() {
        // R-2 (CodeRabbit full review 2026-11-30T18:45Z, round 4 — finding 2):
        // a listing failure on ONE key no longer aborts the whole erasure.
        // The other keys are independent — their versions still enumerate and
        // their identifiers still ride the batched deletes — and only after
        // those complete does the failure re-raise (the tombstone stays
        // PURGE_PENDING for the resubmission sweep; re-deleting an
        // already-deleted versionId is a no-op, so the partial progress is
        // safe to build on). The bucket's versioning-status read itself stays
        // an immediate stop (pinned by the unknown-status tests above).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            String firstKey = "listings/1/survives.jpg";
            String failingKey = "listings/2/listing-fails.jpg";
            String lastKey = "listings/3/survives-too.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class);
                        if (failingKey.equals(request.prefix())) {
                            throw software.amazon.awssdk.services.s3.model.S3Exception.builder()
                                    .statusCode(500)
                                    .message("injected listing failure")
                                    .build();
                        }
                        String key = firstKey.equals(request.prefix()) ? firstKey : lastKey;
                        return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                .versions(java.util.List.of(
                                        software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                .key(key).versionId("v-" + key).build()))
                                .build();
                    });
            givenSuccessfulDeleteObjects();

            org.assertj.core.api.Assertions
                    .assertThatThrownBy(() -> storage.deleteObjects(
                            java.util.List.of(firstKey, failingKey, lastKey)))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .hasMessageContaining("injected listing failure");

            // The two independent keys' identifiers STILL rode the batched
            // deletes before the re-raise — exactly one bounded batch.
            var captor = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(captor.capture());
            var deletedKeys = captor.getAllValues().get(0).delete().objects().stream()
                    .map(software.amazon.awssdk.services.s3.model.ObjectIdentifier::key)
                    .toList();
            org.assertj.core.api.Assertions.assertThat(deletedKeys)
                    .as("the enumerable keys' identifiers ride the batched deletes despite the failing key")
                    .containsExactlyInAnyOrder(firstKey, lastKey);
            var removedMarkers = captor.getAllValues().get(1).delete().objects();
            org.assertj.core.api.Assertions.assertThat(removedMarkers)
                    .extracting(software.amazon.awssdk.services.s3.model.ObjectIdentifier::key)
                    .containsExactlyInAnyOrder(firstKey, lastKey);
            org.assertj.core.api.Assertions.assertThat(removedMarkers)
                    .allSatisfy(item -> org.assertj.core.api.Assertions.assertThat(item.versionId())
                            .isEqualTo("fresh-" + item.key()));
        }
    }

    @Test
    void r5_aFailedBatchStillAttemptsTheNextBatchesVersionsThenReRaises() {
        // R-5 (CodeRabbit full review 2026-11-30T20:38Z, round 5 — finding 3):
        // the flush-level resilience. An ENABLED bucket: the first key rides
        // EXACTLY the 1,000-identifier batch ceiling, that batch fails all
        // three of its own per-batch attempts — and the erasure still
        // continues: the second key's version (the 1,001st identifier) STILL
        // gets its delete attempt, and only then does the first batch's
        // failure re-raise (the rows stay PURGE_PENDING for the retry;
        // re-deleting an already-deleted versionId is a no-op).
        try (S3Presigner presigner = realPresigner()) {
            S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET,
                    Duration.ofMinutes(15), neverOpens());
            String thousandVersionKey = "listings/1/thousand-versions.jpg";
            String singleVersionKey = "listings/2/the-1001st-version.jpg";
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            java.util.List<software.amazon.awssdk.services.s3.model.ObjectVersion> thousandVersions =
                    new java.util.ArrayList<>(1_000);
            for (int i = 0; i < 1_000; i++) {
                thousandVersions.add(software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                        .key(thousandVersionKey).versionId("v-" + i).build());
            }
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class);
                        if (thousandVersionKey.equals(request.prefix())) {
                            return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                    .versions(thousandVersions)
                                    .build();
                        }
                        return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                .versions(java.util.List.of(
                                        software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                .key(singleVersionKey).versionId("v-1001st").build()))
                                .build();
                    });
            // The first batch's three attempts all fail; the FOURTH call —
            // the 1,001st version's own batch — succeeds. (The builder chain's
            // static type is the parent AwsServiceException — the runtime
            // object is the S3Exception the mock throws.)
            software.amazon.awssdk.awscore.exception.AwsServiceException batchFailure =
                    software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(500)
                            .message("injected batch failure")
                            .build();
            when(client.deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class)))
                    .thenThrow(batchFailure, batchFailure, batchFailure)
                    .thenReturn(software.amazon.awssdk.services.s3.model.DeleteObjectsResponse.builder().build());

            org.assertj.core.api.Assertions
                    .assertThatThrownBy(() -> storage.deleteObjects(
                            java.util.List.of(thousandVersionKey, singleVersionKey)))
                    .isInstanceOf(software.amazon.awssdk.services.s3.model.S3Exception.class)
                    .hasMessageContaining("injected batch failure");

            // Exactly four attempts: the failed batch's three retries plus
            // the 1,001st version's own attempt — which carried exactly the
            // single identifier of the second key.
            var attempts = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(5)).deleteObjects(attempts.capture());
            var lastAttempt = attempts.getAllValues().get(3);
            org.assertj.core.api.Assertions.assertThat(lastAttempt.delete().objects())
                    .as("the 1,001st version's delete attempt still happens despite the failed first batch")
                    .hasSize(1);
            org.assertj.core.api.Assertions.assertThat(lastAttempt.delete().objects().get(0).key())
                    .isEqualTo(singleVersionKey);
            org.assertj.core.api.Assertions.assertThat(lastAttempt.delete().objects().get(0).versionId())
                    .isEqualTo("v-1001st");
            var finalMarkerRemoval = attempts.getAllValues().get(4).delete().objects();
            org.assertj.core.api.Assertions.assertThat(finalMarkerRemoval)
                    .singleElement().satisfies(item -> {
                        org.assertj.core.api.Assertions.assertThat(item.key()).isEqualTo(singleVersionKey);
                        org.assertj.core.api.Assertions.assertThat(item.versionId())
                                .isEqualTo("fresh-" + singleVersionKey);
                    });
        }
    }

    @Test
    void g3_uncertainMarkerInstallNeverDeletesTheUnconfirmedKeysVersions() {
        try (S3Presigner presigner = realPresigner()) {
            String failingKey = "listings/1/a-marker-uncertain.jpg";
            String healthyKey = "listings/2/z-marker-confirmed.jpg";
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());

            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        if (failingKey.equals(request.key())) {
                            // A 2xx response without a marker/version id is
                            // not sufficient proof that the read barrier exists.
                            return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder().build();
                        }
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + healthyKey).build();
                    });

            var listedKeys = new java.util.ArrayList<String>();
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class);
                        listedKeys.add(request.prefix());
                        return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                .versions(java.util.List.of(
                                        software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                .key(request.prefix()).versionId("data-v1").build()))
                                .build();
                    });
            givenSuccessfulDeleteObjects();

            org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                            storage.deleteObjects(java.util.List.of(healthyKey, failingKey)))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("refusing to delete any versions");

            org.assertj.core.api.Assertions.assertThat(listedKeys)
                    .as("only a key with a positively confirmed marker may be enumerated")
                    .containsExactly(healthyKey);
            var requests = org.mockito.ArgumentCaptor.forClass(
                    software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class);
            verify(client, org.mockito.Mockito.times(2)).deleteObjects(requests.capture());
            org.assertj.core.api.Assertions.assertThat(requests.getAllValues())
                    .allSatisfy(request -> org.assertj.core.api.Assertions
                            .assertThat(request.delete().objects())
                            .allSatisfy(identifier ->
                                    org.assertj.core.api.Assertions.assertThat(identifier.key())
                                            .isEqualTo(healthyKey)));
        }
    }

    @Test
    void g3_versionedPurgeHoldsTheDistributedLockForSortedKeys() {
        try (S3Presigner presigner = realPresigner()) {
            var lockGroups = new java.util.ArrayList<java.util.List<String>>();
            ObjectPurgeLock lock = (lockedBucket, lockedKeys, action) -> {
                org.assertj.core.api.Assertions.assertThat(lockedBucket).isEqualTo(BUCKET);
                lockGroups.add(java.util.List.copyOf(lockedKeys));
                action.run();
            };
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens(), false, lock);

            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class);
                        return software.amazon.awssdk.services.s3.model.DeleteObjectResponse.builder()
                                .deleteMarker(true).versionId("fresh-" + request.key()).build();
                    });
            when(client.listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class)))
                    .thenAnswer(invocation -> {
                        var request = invocation.getArgument(
                                0, software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class);
                        return software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse.builder()
                                .versions(java.util.List.of(
                                        software.amazon.awssdk.services.s3.model.ObjectVersion.builder()
                                                .key(request.prefix()).versionId("data-v1").build()))
                                .build();
                    });
            givenSuccessfulDeleteObjects();

            storage.deleteObjects(java.util.List.of("listings/2/z.jpg", "listings/1/a.jpg", "listings/2/z.jpg"));

            org.assertj.core.api.Assertions.assertThat(lockGroups)
                    .containsExactly(java.util.List.of("listings/1/a.jpg", "listings/2/z.jpg"));
        }
    }

    @Test
    void g3_markerPermissionDenialFailsClosedWithoutCountingAsStorageOutage() {
        try (S3Presigner presigner = realPresigner()) {
            CircuitBreaker breaker = CircuitBreakerRegistry.of(
                    io.github.resilience4j.circuitbreaker.CircuitBreakerConfig.custom()
                            .failureRateThreshold(50f)
                            .slidingWindowSize(4)
                            .minimumNumberOfCalls(4)
                            .ignoreExceptions(S3CapabilityException.class)
                            .build()).circuitBreaker("mediaStorage-marker-capability");
            S3MediaStorage storage = new S3MediaStorage(
                    presigner, client, BUCKET, Duration.ofMinutes(15), breaker);
            when(client.getBucketVersioning(any(GetBucketVersioningRequest.class)))
                    .thenReturn(GetBucketVersioningResponse.builder()
                            .status(BucketVersioningStatus.ENABLED).build());
            when(client.deleteObject(any(software.amazon.awssdk.services.s3.model.DeleteObjectRequest.class)))
                    .thenThrow(software.amazon.awssdk.services.s3.model.S3Exception.builder()
                            .statusCode(403).message("missing s3:DeleteObject").build());

            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> storage.deleteObjects(java.util.List.of("listings/1/permission-denied.jpg")))
                    .isInstanceOf(S3CapabilityException.class);
            org.assertj.core.api.Assertions.assertThat(breaker.getMetrics().getNumberOfFailedCalls())
                    .as("missing IAM permission is a static capability error, not channel health")
                    .isZero();
            verify(client, org.mockito.Mockito.never())
                    .listObjectVersions(any(software.amazon.awssdk.services.s3.model.ListObjectVersionsRequest.class));
            verify(client, org.mockito.Mockito.never())
                    .deleteObjects(any(software.amazon.awssdk.services.s3.model.DeleteObjectsRequest.class));
        }
    }

    @Test
    void close_shutsDownPresignerAndClient() {
        S3Presigner presigner = org.mockito.Mockito.mock(S3Presigner.class);
        S3MediaStorage storage = new S3MediaStorage(presigner, client, BUCKET, Duration.ofMinutes(15), neverOpens());

        storage.close();

        verify(presigner).close();
        verify(client).close();
    }

    private static MediaProperties.Storage storage(String endpoint, boolean allowInsecure) {
        return new MediaProperties.Storage(endpoint, "auto", BUCKET, "test-access", "test-secret", allowInsecure);
    }

    @Test
    void productionConstructor_rejectsCleartextEndpoint() {
        // CWE-319 / CodeRabbit #241: an http:// endpoint carries SigV4
        // credentials and object bytes in the clear — the production
        // constructor must refuse it before any client or presigner is built.
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> new S3MediaStorage(storage("http://localhost:4566", false), Duration.ofMinutes(15), neverOpens()));

        assertTrue(thrown.getMessage().contains("must use https"));
        assertTrue(thrown.getMessage().contains("http://localhost:4566"));
    }

    @Test
    void productionConstructor_acceptsHttpsEndpoint() {
        // The honest default: https endpoints build normally.
        try (S3MediaStorage storage = new S3MediaStorage(storage("https://media.example.local", false),
                Duration.ofMinutes(15), neverOpens())) {
            assertNotNull(storage);
        }
    }

    @Test
    void productionConstructor_allowsCleartextOnlyWithExplicitOptIn() {
        // The explicit local-emulator escape hatch (allow-insecure-endpoint)
        // is the only way an http endpoint builds.
        try (S3MediaStorage storage = new S3MediaStorage(storage("http://localhost:4566", true),
                Duration.ofMinutes(15), neverOpens())) {
            assertNotNull(storage);
        }
    }
}
