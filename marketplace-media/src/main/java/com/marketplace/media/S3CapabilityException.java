package com.marketplace.media;

import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The S3 identity's documented CAPABILITY/permission set was DENIED — a
 * configuration debt, never channel health (round 10, CodeRabbit
 * 2026-12-01T13:03:40Z on 5c1f37f48; extended to the versioned delete-marker
 * installation permission in the 2026-12-01 G3 erasure remediation).
 *
 * <p>{@code S3MediaStorage}'s erasure/cleanup chain begins with the
 * bucket-capability reads ({@code GetBucketVersioning}, then
 * {@code DeleteObject} to install the versioned read-barrier marker, then
 * {@code ListObjectVersions} for the versioned path). A 401/403 answer there
 * means the storage identity is missing a permission the class's own
 * contract documents as REQUIRED ({@code s3:GetBucketVersioning},
 * {@code s3:DeleteObject}, {@code s3:ListBucketVersions}) — a misconfiguration that must FAIL the
 * erasure loudly (fail-closed: the tombstone stays {@code PURGE_PENDING})
 * but must NOT count against the SHARED {@code mediaStorage} circuit
 * breaker the upload-confirmation path rides: the {@code
 * copyVerifiedObject} legs (HEAD + conditional copy) go through the same
 * breaker, and counting a static permission refusal as a channel failure
 * would open the breaker on repeats and fail NEW upload confirmations
 * before the copy — exactly the degradation the {@code paymentProcessing}
 * and {@code aiChat} instances' documented {@code ignore-exceptions}
 * lists exist to prevent (a state/configuration answer is not a channel
 * outage).</p>
 *
 * <p><b>Mechanism:</b> Resilience4j's documented instance setting
 * {@code ignore-exceptions} — ignored exceptions "are ignored and neither
 * count as failure nor success". The conversion happens INSIDE the
 * breaker's decorated supplier (the ignore predicate sees the exception
 * the lambda throws); {@code application.yml}'s {@code mediaStorage}
 * instance carries this class in its list, pinned by
 * {@code MediaStorageResilienceFilesTest}. The failure semantics NEVER
 * change: the exception PROPAGATES (erasure stays retryable/PURGE_PENDING,
 * the staging cleanup logs it best-effort) — the type only reclassifies
 * the breaker's accounting.</p>
 */
public final class S3CapabilityException extends RuntimeException {

    /**
     * @param operation the S3 capability call that was denied (operation name
     *                  only — never bucket content or keys)
     * @param cause     the carrier SDK exception, preserved for the operator's
     *                  stack trace (its own message carries the SDK's
     *                  status text)
     */
    public S3CapabilityException(String operation, S3Exception cause) {
        super("S3 permission denied on the erasure capability read " + operation
                + " — the storage identity is missing a documented REQUIRED permission"
                + " (see S3MediaStorage's IAM contract); the operation fails closed and does not"
                + " count against the mediaStorage circuit breaker", cause);
    }

    /** Is this SDK answer a permission denial (the reclassification family)? */
    static boolean isPermissionDenial(S3Exception ex) {
        return ex.statusCode() == 401 || ex.statusCode() == 403;
    }
}
