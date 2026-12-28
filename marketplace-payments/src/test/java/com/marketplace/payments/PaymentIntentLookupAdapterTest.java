package com.marketplace.payments;

import com.marketplace.shared.api.PaymentIntentDetails;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PaymentIntentLookupAdapterTest {

    @Mock
    private PaymentIntentRepository repository;

    @Mock
    private PaymentRepository paymentRepository;

    @Mock
    private PaymentRefundOperationRepository refundOperationRepository;

    @InjectMocks
    private com.marketplace.payments.spi.PaymentIntentLookupAdapter adapter;

    @Test
    void findById_returnsDetails() {
        UUID id = UUID.randomUUID();
        UUID bookingId = UUID.randomUUID();
        UUID consumerId = UUID.randomUUID();
        PaymentIntent intent = new PaymentIntent(id, bookingId, consumerId, 5000L, null);

        when(repository.findById(id)).thenReturn(Optional.of(intent));

        Optional<PaymentIntentDetails> result = adapter.findById(id);

        assertTrue(result.isPresent());
        assertEquals(id, result.get().paymentIntentId());
        assertEquals(bookingId, result.get().bookingId());
        assertEquals(consumerId, result.get().consumerId());
        assertEquals("CREATED", result.get().status());
    }

    @Test
    void findById_returnsEmptyWhenNotFound() {
        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

        Optional<PaymentIntentDetails> result = adapter.findById(id);

        assertTrue(result.isEmpty());
    }

    @Test
    void findAllById_resolvesTheWindowInOneRoundTrip() {
        // The V229 reconciliation's batch read (CodeRabbit round 1 on #630):
        // one repository round trip for the whole window — JpaRepository's
        // standard findAllById — with absent ids simply missing.
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        UUID absent = UUID.randomUUID();
        PaymentIntent one = new PaymentIntent(first, null, UUID.randomUUID(), 5000L, null);
        PaymentIntent two = new PaymentIntent(second, null, UUID.randomUUID(), 3000L, null);

        when(repository.findAllById(java.util.List.of(first, second, absent)))
                .thenReturn(java.util.List.of(one, two));

        java.util.List<PaymentIntentDetails> result =
                adapter.findAllById(java.util.List.of(first, second, absent));

        assertEquals(2, result.size());
        assertEquals(first, result.get(0).paymentIntentId());
        assertEquals(second, result.get(1).paymentIntentId());
        verify(repository).findAllById(java.util.List.of(first, second, absent));
    }

    // ------------------------------------------------------------------
    // Agent findings 2026-10-26T13:11 export, row 41 — the checkout leg's
    // payment proof: the settled family is the collected-money family
    // (SUCCEEDED + the refunded states that imply the money landed);
    // every unsettled state and the absent intent answer false.
    // ------------------------------------------------------------------

    @Test
    void isOrderPayableSettled_answersTrueForTheSettledFamily() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(succeeded));
        assertTrue(adapter.isOrderPayableSettled(orderId));

        PaymentIntent refunded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        refunded.markProcessing();
        refunded.markSucceeded();
        refunded.markRefunded();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(refunded));
        assertTrue(adapter.isOrderPayableSettled(orderId));
    }

    @Test
    void isOrderPayableSettled_answersFalseForUnsettledStatesAndTheAbsentIntent() {
        // CREATED and PROCESSING have not collected; FAILED and CANCELLED
        // never will; CANCELLATION_PENDING is the documented race — the
        // remote capture may still win or lose, it is not verified yet.
        UUID orderId = UUID.randomUUID();
        PaymentIntent created = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(created));
        assertFalse(adapter.isOrderPayableSettled(orderId));

        PaymentIntent processing = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        processing.markProcessing();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(processing));
        assertFalse(adapter.isOrderPayableSettled(orderId));

        PaymentIntent pendingRace = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        pendingRace.markProcessing();
        pendingRace.markCancellationPending();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(pendingRace));
        assertFalse(adapter.isOrderPayableSettled(orderId));

        when(repository.findByOrderId(orderId)).thenReturn(Optional.empty());
        assertFalse(adapter.isOrderPayableSettled(orderId));
    }

    // ------------------------------------------------------------------
    // F-003 (adversarial review 2026-12-01) — the booking's payment proof:
    // the same settled family (the payments module's COLLECTED vocabulary),
    // read through the R4-correct deterministic latest-attempt search —
    // never an arbitrary row across a booking's retry history.
    // ------------------------------------------------------------------

    @Test
    void isBookingPayableSettled_answersTrueForTheSettledFamily() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), bookingId, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED))
                .thenReturn(Optional.of(succeeded));
        assertTrue(adapter.isBookingPayableSettled(bookingId));

        // The refunded family implies the money landed at least once — a
        // disputed partial refund does not unpay the stay.
        PaymentIntent partiallyRefunded = new PaymentIntent(
                UUID.randomUUID(), bookingId, UUID.randomUUID(), 5000L, null);
        partiallyRefunded.markProcessing();
        partiallyRefunded.markSucceeded();
        partiallyRefunded.markPartiallyRefunded(1000L);
        when(repository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED))
                .thenReturn(Optional.of(partiallyRefunded));
        assertTrue(adapter.isBookingPayableSettled(bookingId));
    }

    @Test
    void isBookingPayableSettled_answersFalseForTheAbsentIntentAndDelegatesTheSettledFamily() {
        // The unsettled states (CREATED/PROCESSING/CANCELLATION_PENDING/
        // FAILED/CANCELLED) never reach this adapter as query hits — the
        // repository query's own StatusIn(COLLECTED) scope IS the settled
        // family's filter, exactly the R4 model the order twin rides. The
        // unit gate here is the delegation contract: the adapter calls the
        // deterministic latest-attempt search with the COLLECTED family and
        // answers the absent hit with the honest false, never an exception.
        UUID bookingId = UUID.randomUUID();
        when(repository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED))
                .thenReturn(Optional.empty());

        assertFalse(adapter.isBookingPayableSettled(bookingId));

        // The delegation carries the payments module's own settled-family
        // vocabulary — the R4-correct deterministic search, never a
        // reimplementation inside the adapter.
        verify(repository).findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED);
    }

    // F-001: the merchant fulfillment edge's proof is stricter than the
    // delivery leg's settled family — a refunded payment proves money
    // landed once, not that the buyer's money is captured NOW.
    @Test
    void isOrderPaymentCaptured_answersTrueOnlyForTheCurrentSucceededState() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(succeeded));
        assertTrue(adapter.isOrderPaymentCaptured(orderId));

        PaymentIntent partiallyRefunded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        partiallyRefunded.markProcessing();
        partiallyRefunded.markSucceeded();
        partiallyRefunded.markPartiallyRefunded(1000L);
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(partiallyRefunded));
        assertFalse(adapter.isOrderPaymentCaptured(orderId));

        PaymentIntent refunded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        refunded.markProcessing();
        refunded.markSucceeded();
        refunded.markRefunded();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(refunded));
        assertFalse(adapter.isOrderPaymentCaptured(orderId));
    }

    @Test
    void isOrderPaymentCaptured_answersFalseForUnsettledStatesAndTheAbsentIntent() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent created = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(created));
        assertFalse(adapter.isOrderPaymentCaptured(orderId));

        PaymentIntent processing = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        processing.markProcessing();
        when(repository.findByOrderId(orderId)).thenReturn(Optional.of(processing));
        assertFalse(adapter.isOrderPaymentCaptured(orderId));

        when(repository.findByOrderId(orderId)).thenReturn(Optional.empty());
        assertFalse(adapter.isOrderPaymentCaptured(orderId));
    }

    // F-001 follow-up (CodeRabbit full review, Major): the fulfillment
    // edge's serialized read — the same SUCCEEDED-only truth, read through
    // the LOCKING repository query, so a concurrent refund's intent UPDATE
    // serializes against the fulfillment transaction's money check.
    @Test
    void isOrderPaymentCapturedForUpdate_delegatesToTheLockingReadWithTheSameTruth() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.of(succeeded));
        assertTrue(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // The refunded family answers false through the locking read too —
        // a refund that committed before the lock landed is the truth this
        // read observes.
        PaymentIntent refunded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        refunded.markProcessing();
        refunded.markSucceeded();
        refunded.markRefunded();
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.of(refunded));
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // The absent intent — the honest false, never an exception.
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.empty());
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // The delegation contract: the locking query (never the plain read)
        // carries the fulfillment edge's serialized captured-check.
        verify(repository, org.mockito.Mockito.times(3)).findByOrderIdForUpdate(orderId);
        verify(repository, org.mockito.Mockito.never()).findByOrderId(orderId);
    }

    // ------------------------------------------------------------------
    // F-001 follow-up round 8 (CodeRabbit full review, the partial-failure
    // Major): the SUCCEEDED row that is a ROLLBACK ARTIFACT — the remote
    // refund executed at the provider, then the refund's local transaction
    // died and unwrote every local mark. The durable attempt journal
    // (REQUIRES_NEW, committed BEFORE the provider call) is the gate's
    // second truth: while any recorded attempt's refund is not reflected
    // in the local books, "captured" is not proven.
    // ------------------------------------------------------------------

    @Test
    void isOrderPaymentCapturedForUpdate_refusesWhileARecordedRefundIsUnreflected() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent rollbackArtifact = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        rollbackArtifact.markProcessing();
        rollbackArtifact.markSucceeded();
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.of(rollbackArtifact));

        // the payment as the rollback left it: COMPLETED, nothing refunded —
        // while the journal holds an EXECUTED attempt (the provider answered
        // success, the local books never landed the refund)
        Payment payment = Payment.create(rollbackArtifact.getId(), 5000L);
        payment.markCompleted("ch_partial");
        when(paymentRepository.findByPaymentIntentId(rollbackArtifact.getId()))
                .thenReturn(Optional.of(payment));
        PaymentRefundOperation executedButUnreflected =
                new PaymentRefundOperation("key-partial", payment.getId(), 400L, 0L);
        executedButUnreflected.markExecuted("re_partial");
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(executedButUnreflected));

        // the Major's exact scenario: SUCCEEDED + an executed-but-unreflected
        // attempt = goods must NOT ship on remotely-refunded money
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // the same window with a SUBMITTED attempt (pending at the provider —
        // the async safety net has not synced yet) refuses too: fail-closed
        PaymentRefundOperation pendingAtProvider =
                new PaymentRefundOperation("key-pending", payment.getId(), 400L, 0L);
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(pendingAtProvider));
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // the full-refund shape (null amount): an unresolved full attempt on
        // a payment that never reached REFUNDED refuses too
        PaymentRefundOperation unresolvedFullRefund =
                new PaymentRefundOperation("key-full", payment.getId(), null, 0L);
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(unresolvedFullRefund));
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));
    }

    @Test
    void isOrderPaymentCapturedForUpdate_passesWhenEveryRecordedRefundIsReflected() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.of(succeeded));

        // the books landed the recorded attempt's refund (500 cumulative >=
        // 0 baseline + 400 amount) — and a sibling refund advanced the books
        // past ANOTHER attempt's baseline too: every attempt is reflected,
        // so the SUCCEEDED truth stands (the fulfill edge's honest answer).
        Payment payment = Payment.create(succeeded.getId(), 5000L);
        payment.markCompleted("ch_reflected");
        payment.markPartiallyRefunded(500L);
        when(paymentRepository.findByPaymentIntentId(succeeded.getId()))
                .thenReturn(Optional.of(payment));
        PaymentRefundOperation reflectedAttempt =
                new PaymentRefundOperation("key-r", payment.getId(), 400L, 0L);
        reflectedAttempt.markExecuted("re_r");
        PaymentRefundOperation reflectedSibling =
                new PaymentRefundOperation("key-s", payment.getId(), 100L, 0L);
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(reflectedAttempt, reflectedSibling));

        assertTrue(adapter.isOrderPaymentCapturedForUpdate(orderId));
    }

    /**
     * F-001 follow-up round 9 (CodeRabbit, the definitive-rejection Major) —
     * the reviewer's requested gate test: a refund attempt the provider
     * DEFINITIVELY rejected passes through the fulfillment gate. The
     * provider's named non-success answer is the reconciliation's negative
     * resolution (the money never moved and never will under that key), so a
     * REJECTED row never keeps a paid order blocked — even though its frozen
     * baseline-plus-amount (0 + 400) is NOT reflected in the books (0). The
     * fail-closed halves stay closed: a sibling SUBMITTED attempt in the
     * same journal still refuses.
     */
    @Test
    void isOrderPaymentCapturedForUpdate_definitivelyRejectedAttemptPassesThroughTheGate() {
        UUID orderId = UUID.randomUUID();
        PaymentIntent succeeded = new PaymentIntent(UUID.randomUUID(), null, UUID.randomUUID(), 5000L, null);
        succeeded.markProcessing();
        succeeded.markSucceeded();
        when(repository.findByOrderIdForUpdate(orderId)).thenReturn(Optional.of(succeeded));

        // the books as they stand: nothing refunded — the rejected attempt's
        // frozen 400 never landed (and never will)
        Payment payment = Payment.create(succeeded.getId(), 5000L);
        payment.markCompleted("ch_rejected");
        when(paymentRepository.findByPaymentIntentId(succeeded.getId()))
                .thenReturn(Optional.of(payment));

        // the REJECTED row alone: resolved-negative — the gate opens
        PaymentRefundOperation rejected =
                new PaymentRefundOperation("key-rejected", payment.getId(), 400L, 0L);
        rejected.markRejected();
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(rejected));
        assertTrue(adapter.isOrderPaymentCapturedForUpdate(orderId));

        // the same journal holding a REJECTED row AND a live SUBMITTED sibling
        // (a retried attempt in flight): the unresolved sibling still refuses
        // — only definitive answers lift the block
        PaymentRefundOperation retriedAttemptInFlight =
                new PaymentRefundOperation("key-retry", payment.getId(), 400L, 0L);
        when(refundOperationRepository.findByPaymentIdIn(java.util.List.of(payment.getId())))
                .thenReturn(java.util.List.of(rejected, retriedAttemptInFlight));
        assertFalse(adapter.isOrderPaymentCapturedForUpdate(orderId));    }
}
