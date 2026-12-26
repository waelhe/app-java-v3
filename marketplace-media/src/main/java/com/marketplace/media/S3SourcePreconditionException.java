package com.marketplace.media;

import software.amazon.awssdk.services.s3.model.S3Exception;

/**
 * The staged upload's CONDITIONAL COPY rejected its source precondition
 * (x-amz-copy-source-if-match): the staged object changed between the HEAD
 * verification and the CopyObject — a CLIENT-side upload race, never channel
 * health (round 11, CodeRabbit 2026-12-01T15:30:50Z on 98a15ff26 — the IikS
 * finding).
 *
 * <p>The reclassification happens INSIDE the {@code mediaStorage} breaker's
 * decorated runnable (the ignore predicate classifies the exception the
 * lambda throws): {@code application.yml}'s {@code mediaStorage} instance
 * ignores this type alongside {@link S3CapabilityException}, so a handful of
 * racing confirmations cannot open the SHARED breaker and fail unrelated
 * media calls (upload confirmations, thumbnails, deletion, purge) for the
 * breaker's open window. 5xx answers stay counted (the isolation is narrow),
 * and the caller-facing contract is unchanged: the outer catch maps this
 * type to the same {@code ConflictException} ("upload again") the pre-fix
 * 412 branch answered.</p>
 */
public final class S3SourcePreconditionException extends RuntimeException {

    public S3SourcePreconditionException(S3Exception cause) {
        super("The staged source changed between the HEAD verification and the conditional copy"
                + " (x-amz-copy-source-if-match rejected) — the confirmation answers its client"
                + " conflict without counting toward the mediaStorage circuit breaker", cause);
    }
}
