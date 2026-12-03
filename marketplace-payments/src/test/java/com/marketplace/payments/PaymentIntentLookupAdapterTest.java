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
}
