package com.marketplace.payments;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

/**
 * Review round 1 (the payments trio): the journal writer for
 * dispute-scoped remote refund operations. Every method runs in its own
 * {@code REQUIRES_NEW} transaction — the journal MUST survive the
 * resolve transaction's rollback window, which is exactly the window
 * where the remote refund executed at the provider while every local
 * write (the books, the dispute row, the resolution) died.
 *
 * <p>The Spring proxy note: this is a dedicated bean precisely because
 * {@code REQUIRES_NEW} never applies through a self-invocation — the
 * payments service calls THROUGH the proxy, and each journal write
 * commits or rolls back on its own.</p>
 */
@Service
public class PaymentRefundOperationJournal {

    private static final Logger log = LoggerFactory.getLogger(PaymentRefundOperationJournal.class);

    private final PaymentRefundOperationRepository repository;

    PaymentRefundOperationJournal(PaymentRefundOperationRepository repository) {
        this.repository = repository;
    }

    /**
     * The read-only lookup of an already-submitted operation — no creation,
     * no independent transaction (review round 2, the freeze-order finding):
     * the caller validates the refund request (the cap) BEFORE the first
     * VALID submission freezes anything, so an over-cap first request must
     * never reach the find-or-create path and poison the record.
     */
    public PaymentRefundOperation findSubmitted(String idempotencyKey) {
        return repository.findById(idempotencyKey).orElse(null);
    }

    /**
     * The submission freeze: returns the operation's PERSISTED record —
     * the first submission's row, whatever later submissions carry. The
     * first caller's amount and books-snapshot are the frozen truth every
     * retry is checked against; the transaction commits immediately, so
     * the freeze outlives the caller's own rollback.
     *
     * <p>F-001 follow-up round 10 (CodeRabbit, the re-submission Major): a
     * RE-Submission under a previously REJECTED key flips the row back to
     * SUBMITTED right here — this very REQUIRES_NEW transaction commits the
     * flip BEFORE the re-submission's provider call. The provider may have
     * deleted the old idempotency record (24-hour retention) and would
     * create a FRESH refund for the retried request, so the stale REJECTED
     * verdict must never mask the new attempt's unknown fate: a pending or
     * errored re-submission blocks the fulfillment gate again, exactly like
     * the first attempt. An EXECUTED row is never flipped — the executed
     * truth is final and the books predicate governs it.</p>
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public PaymentRefundOperation ensureSubmitted(String idempotencyKey, UUID paymentId,
                                                  Long amountCents, long booksAtSubmitCents) {
        PaymentRefundOperation found = repository.findById(idempotencyKey).orElse(null);
        if (found == null) {
            PaymentRefundOperation born =
                    new PaymentRefundOperation(idempotencyKey, paymentId, amountCents, booksAtSubmitCents);
            PaymentRefundOperation persisted = repository.save(born);
            log.info("Dispute refund operation submitted: key={}, payment={}, amount={} cents, books-at-submit={} cents",
                    idempotencyKey, paymentId, amountCents, booksAtSubmitCents);
            return persisted;
        }
        if ("REJECTED".equals(found.getStatus())) {
            found.markResubmitted();
            log.info("Refund operation {} re-submitted — the attempt is in flight again (was REJECTED)",
                    idempotencyKey);
        }
        return found;
    }

    /**
     * The provider's answer: the remote refund executed — its identifier
     * is the durable local identity that outlives the provider's own
     * 24-hour idempotency-record retention.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markExecuted(String idempotencyKey, String remoteRefundId) {
        repository.findById(idempotencyKey).ifPresent(operation -> {
            if ("EXECUTED".equals(operation.getStatus())) {
                log.debug("Dispute refund operation {} already recorded EXECUTED (refund {})",
                        idempotencyKey, operation.getRemoteRefundId());
                return;
            }
            operation.markExecuted(remoteRefundId);
            log.info("Dispute refund operation executed: key={}, remote refund={}",
                    idempotencyKey, remoteRefundId);
        });
    }

    /**
     * F-001 follow-up round 9 (CodeRabbit, the definitive-rejection Major):
     * the provider's DEFINITIVE negative answer — the channel returned a
     * named non-success status (the reconciliation's negative resolution:
     * the money never moved and never will under this key), recorded in the
     * journal's own REQUIRES_NEW transaction so it survives the very
     * ConflictException the refund path throws right after. Without it the
     * attempt row stays SUBMITTED forever and the fulfillment gate keeps
     * refusing a PAID order whose refund simply failed — the regression the
     * round-8 generalization introduced on the admin path. A
     * connection-level exception never reaches this method: an unknown fate
     * keeps the attempt SUBMITTED (fail-closed), and a later successful
     * retry under the same key overwrites REJECTED with EXECUTED.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markRejected(String idempotencyKey) {
        repository.findById(idempotencyKey).ifPresent(operation -> {
            if ("REJECTED".equals(operation.getStatus())) {
                log.debug("Refund operation {} already recorded REJECTED", idempotencyKey);
                return;
            }
            // The executed truth is FINAL for this key: the provider's
            // idempotency contract replays the same answer for the same key,
            // so a rejection arriving after an execution can only mean the
            // provider violated its own replay contract — the stronger truth
            // (the money moved, with its durable remote identity) is the
            // one the books predicate must keep judging.
            if ("EXECUTED".equals(operation.getStatus())) {
                log.warn("Refund operation {} already recorded EXECUTED (remote refund {}) — a"
                                + " later rejection under the same key cannot erase the execution truth",
                        idempotencyKey, operation.getRemoteRefundId());
                return;
            }
            operation.markRejected();
            log.info("Refund operation definitively rejected by the provider: key={}", idempotencyKey);
        });
    }
}
