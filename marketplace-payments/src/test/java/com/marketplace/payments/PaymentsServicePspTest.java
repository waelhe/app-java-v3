package com.marketplace.payments;

import com.marketplace.shared.api.ServiceUnavailableException;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.core.Authentication;

import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.argThat;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Pins the channel-activation semantics of the PSP layer (roadmap B3):
 * <ul>
 *   <li>inert channel — processIntent keeps the byte-for-byte legacy behavior
 *       (no remote call, null clientSecret)</li>
 *   <li>bound channel — remote intent created with the deterministic
 *       idempotency key, psp_intent_id link assigned, clientSecret returned</li>
 *   <li>Stripe webhook — 503 SU-001 when unbound; verified dispatch with
 *       psp_intent_id fallback resolution when bound</li>
 *   <li>L19 closed loop — payment_intent.payment_failed flips intent+payment
 *       to FAILED; charge.refunded syncs the remote cumulative actual; the
 *       bound-channel refund derives one idempotency key per request state</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class PaymentsServicePspTest {

    private final PaymentIntentRepository intentRepository = mock(PaymentIntentRepository.class);
    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final PaymentWebhookEventRepository webhookEventRepository = mock(PaymentWebhookEventRepository.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
    private final com.marketplace.shared.api.BookingParticipantProvider bookingParticipantProvider =
            mock(com.marketplace.shared.api.BookingParticipantProvider.class);
    private final PaymentWebhookSecurity webhookSecurity = mock(PaymentWebhookSecurity.class);
    @Mock
    private PspChannel pspChannel;
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PspChannel> boundChannel = mock(ObjectProvider.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PspChannel> inertChannel = mock(ObjectProvider.class);
    private final PaymentRefundOperationJournal refundOperationJournal =
            mock(PaymentRefundOperationJournal.class);
    private final Authentication authentication = mock(Authentication.class);

    private PaymentsService service(ObjectProvider<PspChannel> channel) {
        WebhookEventRecorder recorder = new WebhookEventRecorder(webhookEventRepository);
        return new PaymentsService(intentRepository, paymentRepository, webhookEventRepository,
                eventPublisher, currentUserProvider, bookingParticipantProvider, webhookSecurity,
                recorder,
                new PaymentIntentSettlementService(intentRepository, paymentRepository, eventPublisher, recorder),
                new SettlementEligibilityService(mock(com.marketplace.shared.api.LedgerReadPort.class), intentRepository, bookingParticipantProvider),
                channel, new CommissionProperties(java.math.BigDecimal.valueOf(0.10)), refundOperationJournal);
    }

    private PaymentIntent ownedIntent() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, "key-1", null);
        UUID consumerId = intent.getConsumerId();
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);
        when(intentRepository.findById(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        return intent;
    }

    @Test
    void processIntent_inertChannel_keepsLegacyBehavior() {
        PaymentIntent intent = ownedIntent();
        when(inertChannel.getIfAvailable()).thenReturn(null);

        PaymentsService.ProcessIntentResult result =
                service(inertChannel).processIntent(intent.getId(), authentication);

        assertEquals(PaymentIntentStatus.PROCESSING, result.intent().getStatus());
        assertNull(result.clientSecret(), "inert channel must not leak a client secret");
        assertNull(result.intent().getPspIntentId(), "inert channel must not link a PSP intent");
        verifyNoInteractions(pspChannel);
    }

    @Test
    void processIntent_boundChannel_createsRemoteIntentWithDeterministicKey() {
        PaymentIntent intent = ownedIntent();
        UUID intentId = intent.getId();
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteIntent(eq(intentId), eq(5000L), eq("SAR"),
                eq("marketplace-intent-" + intentId)))
                .thenReturn(new PspChannel.RemoteIntent("pi_remote_1", "pi_remote_1_secret"));

        PaymentsService.ProcessIntentResult result =
                service(boundChannel).processIntent(intentId, authentication);

        assertEquals(PaymentIntentStatus.PROCESSING, result.intent().getStatus());
        assertEquals("pi_remote_1", result.intent().getPspIntentId());
        assertEquals("pi_remote_1_secret", result.clientSecret());
        // Retry replay: same key derived from the SAME local intent id —
        // the official idempotency contract.
        verify(pspChannel).createRemoteIntent(eq(intentId), anyLong(), anyString(),
                eq("marketplace-intent-" + intentId));
    }

    @Test
    void handleStripeWebhook_unboundChannel_answers503() {
        when(inertChannel.getIfAvailable()).thenReturn(null);

        ServiceUnavailableException thrown = assertThrows(ServiceUnavailableException.class,
                () -> service(inertChannel).handleStripeWebhook("{}", "t=1,v1=x"));

        assertTrue(thrown.getMessage().contains("PAYMENTS_STRIPE_API_KEY"));
    }

    @Test
    void handleStripeWebhook_metadataResolution_dispatchesVerifiedEvent() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_9")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_9", "payment_intent.succeeded",
                        intentId, "pi_remote_9", null));
        intent.markProcessing();
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        verify(webhookEventRepository).saveAndFlush(argThat(ev -> "stripe".equals(ev.getProvider())
                && "evt_9".equals(ev.getEventId())));
        assertEquals(PaymentIntentStatus.SUCCEEDED, intent.getStatus());
    }

    @Test
    void handleStripeWebhook_pspLinkFallback_resolvesIntentWithoutMetadata() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_10")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_10", "payment_intent.succeeded",
                        null, "pi_remote_10", null));
        intent.assignPspIntentId("pi_remote_10");
        intent.markProcessing();
        when(intentRepository.findByPspIntentId("pi_remote_10")).thenReturn(Optional.of(intent));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        assertEquals(PaymentIntentStatus.SUCCEEDED, intent.getStatus());
    }

    @Test
    void handleStripeWebhook_duplicateEvent_isIdempotent() {
        UUID intentId = UUID.randomUUID(); // metadata id — never dispatched on a duplicate
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_11", "payment_intent.succeeded",
                        intentId, "pi_11", null));
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_11")).thenReturn(Optional.of(mock(PaymentWebhookEvent.class)));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertFalse(created, "a replayed Stripe notification must not re-dispatch");
        verify(webhookEventRepository, never()).saveAndFlush(any());
    }

    @Test
    void handleStripeWebhook_concurrentDuplicateInsert_answersAlreadyProcessed() {
        // CodeRabbit #241: two concurrent deliveries of the same event both
        // pass the provider-scoped findByProviderAndEventId lookup (B5). The
        // recorder's flushed insert is the serialization point — the loser
        // (unique (provider, event_id) violation crossing the recorder's
        // transactional boundary) is answered already-processed (false / HTTP
        // 200), never a 5xx, and never dispatches.
        UUID intentId = UUID.randomUUID();
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_12", "payment_intent.succeeded",
                        intentId, "pi_12", null));
        // Pre-check: absent; post-DIVE re-check: the winner's row exists.
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_12"))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(mock(PaymentWebhookEvent.class)));
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenThrow(new org.springframework.dao.DataIntegrityViolationException(
                        "duplicate key value violates unique constraint"));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertFalse(created, "the losing concurrent delivery is the already-processed replay");
        verify(intentRepository, never()).findById(any());
    }

    @Test
    void handleStripeWebhook_unresolvedSucceededEvent_isRejectedBeforeRecording() {
        // CodeRabbit #241 (swallowed event): a payment_intent.succeeded event
        // whose intent cannot be resolved would previously be recorded and
        // acknowledged — then deduplicated forever while the intent was never
        // confirmed. It must be rejected BEFORE recording so Stripe retries
        // it (non-2xx), by which time the intent resolves via metadata or the
        // V33 psp_intent_id link.
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_13", "payment_intent.succeeded",
                        null, "pi_unlinked_13", null));
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_13")).thenReturn(Optional.empty());
        when(intentRepository.findByPspIntentId("pi_unlinked_13")).thenReturn(Optional.empty());

        com.marketplace.shared.api.ConflictException thrown = assertThrows(
                com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig"));

        assertTrue(thrown.getMessage().contains("evt_13"));
        // Rejected BEFORE the dedup row exists — the retry is not blocked.
        verify(webhookEventRepository, never()).saveAndFlush(any());
        verify(webhookEventRepository, never()).deleteByProviderAndEventId(eq("stripe"), any());
    }

    @Test
    void assignPspIntentId_repeatedSameLink_isIdempotent_conflictRejected() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 100L, null, null, null);
        intent.assignPspIntentId("pi_a");
        intent.assignPspIntentId("pi_a");
        assertEquals("pi_a", intent.getPspIntentId());
        assertThrows(IllegalStateException.class, () -> intent.assignPspIntentId("pi_b"));
    }

    // ---- L19: the closed payment loop (roadmap §5 Layer 19) ----

    /** Acceptance 1: a provider-confirmed failure flips intent+payment to FAILED. */
    @Test
    void handleStripeWebhook_paymentFailed_flipsIntentAndPaymentToFailed() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_14")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        intent.markProcessing();
        Payment payment = Payment.create(intentId, 5000L);
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_14", "payment_intent.payment_failed",
                        intentId, "pi_remote_14", null));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        assertEquals(PaymentIntentStatus.FAILED, intent.getStatus());
        assertEquals(PaymentStatus.FAILED, payment.getStatus());
        verify(eventPublisher).publishEvent(
                new com.marketplace.shared.api.PaymentStateChangedEvent(intentId, "FAILED"));
    }

    /** Acceptance 3 via the webhook net: local books follow the remote cumulative. */
    @Test
    void handleStripeWebhook_chargeRefunded_syncsRemoteCumulative() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_15")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        intent.markProcessing();
        intent.markSucceeded();
        Payment payment = Payment.create(intentId, 5000L);
        payment.markCompleted("ch_15");
        // A dashboard partial refund of 300 — local state still zero.
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_15", "charge.refunded",
                        null, "pi_remote_15", new PspChannel.RefundSnapshot(300L)));
        when(intentRepository.findByPspIntentId("pi_remote_15")).thenReturn(Optional.of(intent));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, payment.getStatus());
        assertEquals(300L, payment.getRefundedAmountCents());
        assertEquals(Long.valueOf(300L), intent.getRefundedAmountCents());
        verify(intentRepository).save(intent);
    }

    /** Same snapshot redelivered under a new event id: no-op, no state-machine violation. */
    @Test
    void handleStripeWebhook_chargeRefunded_alreadySynced_isANoOp() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_16")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        intent.markProcessing();
        intent.markSucceeded();
        intent.markPartiallyRefunded(300L);
        Payment payment = Payment.create(intentId, 5000L);
        payment.markCompleted("ch_16");
        payment.markPartiallyRefunded(300L);
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_16", "charge.refunded",
                        intentId, "pi_remote_16", new PspChannel.RefundSnapshot(300L)));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, payment.getStatus());
        assertEquals(300L, payment.getRefundedAmountCents());
        verify(intentRepository, never()).save(any());
    }

    /** Acceptance 2: one remote refund call with the derived idempotency key. */
    @Test
    void refundPayment_boundChannelAndLinkedIntent_callsRemoteRefundOnceWithDerivedKey() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_r1");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r1");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(eq("pi_remote_r1"), eq(400L),
                eq("marketplace-refund-" + payment.getId() + "-0-400")))
                .thenReturn(new PspChannel.RemoteRefund("re_r1", "succeeded", 400L));

        Payment result = service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        verify(pspChannel, times(1)).createRemoteRefund(eq("pi_remote_r1"), eq(400L), anyString());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(400L, result.getRefundedAmountCents());
        assertEquals(Long.valueOf(400L), intent.getRefundedAmountCents());
    }

    /**
     * F-001 follow-up (CodeRabbit full review on de08808, Minor — the
     * provider-call window): the refund takes the intent row's
     * PESSIMISTIC_WRITE BEFORE the remote call, and the surrounding
     * transaction holds it through the local books write — the locked
     * load is the serialization half that closes the window where the
     * remote money already returned but the local row still reads
     * SUCCEEDED, the exact state the fulfillment gate's locked read
     * (findByOrderIdForUpdate) must never observe as capture truth. The
     * InOrder verification pins the ordering that makes the two locked
     * halves one critical section: refund commits first -> the gate
     * answers the refunded truth; gate commits first -> the refund lands
     * on the FULFILLED order (the legitimate fulfill-then-refund order).
     */
    @Test
    void refundPayment_takesTheIntentRowLockBeforeTheProviderCall() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_lock");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_lock");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(eq("pi_remote_lock"), eq(400L), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_lock", "succeeded", 400L));

        service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        // the lock is taken BEFORE the provider call — and the plain
        // findById is never the refund's window onto the row
        org.mockito.InOrder inOrder = org.mockito.Mockito.inOrder(intentRepository, pspChannel);
        inOrder.verify(intentRepository).findByIdForUpdate(intent.getId());
        inOrder.verify(pspChannel).createRemoteRefund(eq("pi_remote_lock"), eq(400L), anyString());
        verify(intentRepository, org.mockito.Mockito.never()).findById(intent.getId());
    }

    /**
     * F-001 follow-up (CodeRabbit round 8, the partial-failure Major): the
     * refund path records its DURABLE attempt in the operation journal —
     * its own REQUIRES_NEW transaction, committed BEFORE the provider call
     * — on EVERY scope (the admin's state-derived key here, not just the
     * dispute's pre-check). The row is what survives the rollback window
     * where the remote refund executed while every local write died, and
     * the fulfillment gate's locked captured-read consults it: an attempt
     * whose refund is not reflected in the local books keeps the gate
     * closed (goods never ship on remotely-refunded money).
     */
    @Test
    void refundPayment_recordsTheDurableAttemptBeforeTheProviderCall() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_attempt");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_attempt");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        String derivedKey = "marketplace-refund-" + payment.getId() + "-0-400";
        when(pspChannel.createRemoteRefund(eq("pi_remote_attempt"), eq(400L), eq(derivedKey)))
                .thenReturn(new PspChannel.RemoteRefund("re_attempt", "succeeded", 400L));

        service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        // the durable attempt is journaled BEFORE the provider call — the
        // row exists even if every local write after it dies — and the
        // provider's success identity is recorded EXECUTED for the same key
        org.mockito.InOrder attemptOrder =
                org.mockito.Mockito.inOrder(refundOperationJournal, pspChannel);
        attemptOrder.verify(refundOperationJournal)
                .ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        attemptOrder.verify(pspChannel).createRemoteRefund(eq("pi_remote_attempt"), eq(400L), eq(derivedKey));
        verify(refundOperationJournal).markExecuted(derivedKey, "re_attempt");
    }

    /**
     * The partial-failure Major's pending leg: a refund created at the
     * provider but not yet completed (PENDING_AT_PROVIDER) leaves the local
     * books untouched — so the durable attempt stays UNRESOLVED (no
     * EXECUTED identity, the books never advanced). The fulfillment gate
     * must keep answering "not captured" in that window: the money's fate
     * is unsettled until the charge.refunded webhook syncs the books or a
     * retried submission reconciles the truth.
     */
    @Test
    void refundPayment_pendingAtProviderLeavesTheDurableAttemptUnresolved() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_pending");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_pending");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        String derivedKey = "marketplace-refund-" + payment.getId() + "-0-400";
        when(pspChannel.createRemoteRefund(eq("pi_remote_pending"), eq(400L), eq(derivedKey)))
                .thenReturn(new PspChannel.RemoteRefund("re_pending", "pending", 0L));

        service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        // the attempt was journaled before the provider call, but NO
        // executed identity is recorded — the row stays the unresolved
        // truth the fulfillment gate reads
        verify(refundOperationJournal).ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        verify(refundOperationJournal, org.mockito.Mockito.never()).markExecuted(anyString(), anyString());
    }

    /**
     * The V230 return-scoped key (the RMA completion edge): a completing
     * return's refund derives the STABLE return-scoped PSP idempotency key —
     * payment + return + frozen amount, deliberately NOT the refunded-so-far
     * state — so a retried completion after a sibling return's refund advanced
     * the cumulative total re-derives the SAME key and replays the one remote
     * refund instead of double-charging (the review's Major finding).
     */
    @Test
    void refundPayment_returnScopedRefund_derivesTheStableReturnKey() {
        UUID returnId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_r3");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r3");
        // a sibling return's refund already advanced the cumulative actual —
        // the state-derived key would have drifted past it; the return-scoped
        // key must not care
        payment.markPartiallyRefunded(1000L);
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(eq("pi_remote_r3"), eq(1500L),
                eq("marketplace-refund-" + payment.getId() + "-return-" + returnId + "-1500")))
                .thenReturn(new PspChannel.RemoteRefund("re_r3", "succeeded", 2500L));

        Payment result = service(boundChannel)
                .refundPayment(payment.getId(), 1500L,
                        PaymentsService.StableRefundScope.forReturn(returnId)).payment();

        // the remote cumulative actual (2500 = the sibling's 1000 + this 1500) wins
        verify(pspChannel, times(1)).createRemoteRefund(eq("pi_remote_r3"), eq(1500L),
                eq("marketplace-refund-" + payment.getId() + "-return-" + returnId + "-1500"));
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(2500L, result.getRefundedAmountCents());
    }

    /**
     * The key's stability contract, pinned pure (no channel): the same
     * completing return re-derives the same key regardless of the
     * refunded-so-far state; a different return or amount derives a
     * different one; a null amount reads "full".
     */
    @Test
    void returnScopedRefundIdempotencyKey_isStableForTheSameReturnOnly() {
        UUID paymentId = UUID.randomUUID();
        UUID returnId = UUID.randomUUID();
        UUID otherReturnId = UUID.randomUUID();

        String first = PaymentsService.returnScopedRefundIdempotencyKey(paymentId, returnId, 1500L);
        String retried = PaymentsService.returnScopedRefundIdempotencyKey(paymentId, returnId, 1500L);
        String full = PaymentsService.returnScopedRefundIdempotencyKey(paymentId, returnId, null);
        String sibling = PaymentsService.returnScopedRefundIdempotencyKey(paymentId, otherReturnId, 1500L);
        String otherAmount = PaymentsService.returnScopedRefundIdempotencyKey(paymentId, returnId, 2500L);

        assertEquals(first, retried, "the same return must re-derive the same key");
        assertEquals("marketplace-refund-" + paymentId + "-return-" + returnId + "-1500", first);
        assertEquals("marketplace-refund-" + paymentId + "-return-" + returnId + "-full", full);
        assertNotEquals(first, sibling, "a sibling return's key differs");
        assertNotEquals(first, otherAmount, "a different frozen amount differs");
    }

    /**
     * Row 35 (agent findings 2026-10-26): the dispute refund's FROZEN
     * operation key, pinned pure — the finding's own rollback window. A
     * partial refund X executes at the PSP inside a resolve transaction
     * that rolls back; the charge.refunded webhook then syncs the local
     * books to X, so the state-derived key's refunded-so-far leg drifts
     * and the retry would pay X a SECOND time. The dispute-scoped key
     * carries neither the amount nor the refunded-so-far state: the same
     * dispute re-derives the SAME key across the whole window — and a
     * re-approved amount reconciles against the SAME operation instead of
     * opening a second refund.
     */
    @Test
    void disputeScopedRefundIdempotencyKey_freezesTheOperationAcrossTheRollbackWindow() {
        UUID paymentId = UUID.randomUUID();
        UUID disputeId = UUID.randomUUID();
        UUID otherDispute = UUID.randomUUID();

        String firstAttempt = PaymentsService.disputeScopedRefundIdempotencyKey(paymentId, disputeId);
        String retryAfterWebhookSync = PaymentsService.disputeScopedRefundIdempotencyKey(paymentId, disputeId);
        String reApprovedAmount = PaymentsService.disputeScopedRefundIdempotencyKey(paymentId, disputeId);
        String sibling = PaymentsService.disputeScopedRefundIdempotencyKey(paymentId, otherDispute);

        assertEquals("marketplace-refund-" + paymentId + "-dispute-" + disputeId, firstAttempt);
        assertEquals(firstAttempt, retryAfterWebhookSync,
                "the retry after the webhook's cumulative sync re-derives the SAME key");
        assertEquals(firstAttempt, reApprovedAmount,
                "a re-approved amount reconciles against the SAME operation");
        assertNotEquals(firstAttempt, sibling, "a sibling dispute's key differs");
        assertNotEquals(firstAttempt,
                PaymentsService.refundIdempotencyKey(paymentId, 1000L, 1500L),
                "the frozen operation key is never the state-derived one");
    }

    /** Acceptance 3: the remote cumulative wins over the local sum (divergence case). */
    @Test
    void refundPayment_partialRefundAppliesRemoteCumulative() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_r2");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r2");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        // Remote says 800 total (a dashboard refund of 400 existed) while the
        // local request only accounts for its own 400 — the books follow remote.
        when(pspChannel.createRemoteRefund(eq("pi_remote_r2"), any(), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_r2", "succeeded", 800L));

        Payment result = service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(800L, result.getRefundedAmountCents());
        assertEquals(Long.valueOf(800L), intent.getRefundedAmountCents());
    }

    /** Acceptance 4 mirror: channel bound but intent unlinked — internal path, no remote call. */
    @Test
    void refundPayment_unlinkedIntent_keepsInternalPath() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r3");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        verify(pspChannel, never()).createRemoteRefund(any(), any(), any());
        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(400L, result.getRefundedAmountCents());
    }

    /** Acceptance 2 + CodeRabbit round 1: a PENDING remote refund moves no money yet — books untouched. */
    @Test
    void refundPayment_pendingRemoteRefund_leavesLocalBooksUntouched() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_r4");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r4");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(any(), any(), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_r4", "pending", 0L));

        Payment result = service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        assertEquals(PaymentStatus.COMPLETED, result.getStatus());
        assertEquals(0L, result.getRefundedAmountCents());
        verify(intentRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    /** A non-succeeded/non-pending remote status is a loud conflict — no silent local advance. */
    @Test
    void refundPayment_failedRemoteRefundStatus_throwsConflict() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_r5");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_r5");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(any(), any(), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_r5", "failed", 0L));

        com.marketplace.shared.api.ConflictException thrown = assertThrows(
                com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));

        assertTrue(thrown.getMessage().contains("failed"));
        verify(intentRepository, never()).save(any());
        // F-001 follow-up round 9 (the definitive-rejection Major): the named
        // non-success status is the provider's DEFINITIVE answer — journaled
        // REJECTED (in its own REQUIRES_NEW transaction, surviving this very
        // throw) so the fulfillment gate never keeps the PAID order blocked on
        // a refund that definitively never happened; no executed identity is
        // ever recorded for it
        verify(refundOperationJournal).markRejected("marketplace-refund-" + payment.getId() + "-0-400");
        verify(refundOperationJournal, org.mockito.Mockito.never()).markExecuted(anyString(), anyString());
    }

    /**
     * F-001 follow-up round 11 (CodeRabbit, the non-final-status Major): only
     * the provider's TERMINAL failure statuses (failed, canceled) are a
     * definitive rejection — REJECTED, the free pass that lifts the
     * fulfillment block. A NON-final named status — requires_action above
     * all, or any status this channel version does not know — may still
     * complete at the provider later (requires_action resolves into a real
     * refund once the action lands), so recording it REJECTED would hand
     * the stale free pass to a refund that later completes. The attempt row
     * stays SUBMITTED and the gate keeps refusing until the charge.refunded
     * sync or a retried submission settles the truth.
     */
    @Test
    void refundPayment_nonFinalProviderStatusStaysSubmitted_terminalCanceledIsRecordedRejected() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_status");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_status");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        String derivedKey = "marketplace-refund-" + payment.getId() + "-0-400";
        when(pspChannel.createRemoteRefund(eq("pi_remote_status"), eq(400L), eq(derivedKey)))
                .thenReturn(new PspChannel.RemoteRefund("re_ra", "requires_action", 0L))
                .thenReturn(new PspChannel.RemoteRefund("re_cx", "canceled", 0L));

        // the NON-final status: a loud conflict, but NO definitive record —
        // the attempt row stays SUBMITTED and the gate keeps refusing
        com.marketplace.shared.api.ConflictException nonFinal = assertThrows(
                com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));
        assertTrue(nonFinal.getMessage().contains("requires_action"));
        verify(refundOperationJournal, org.mockito.Mockito.never()).markRejected(anyString());

        // the TERMINAL canceled status (like failed): the definitive
        // rejection is recorded — the money will never move under this key
        com.marketplace.shared.api.ConflictException terminal = assertThrows(
                com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));
        assertTrue(terminal.getMessage().contains("canceled"));
        verify(refundOperationJournal).markRejected(derivedKey);
        verify(refundOperationJournal, org.mockito.Mockito.never()).markExecuted(anyString(), anyString());
    }

    /**
     * The definitive-rejection Major's OTHER half (the reviewer's prescribed
     * asymmetry): a connection-level exception from the channel itself is an
     * UNKNOWN fate — the request may have landed and a remote refund may
     * follow. The durable attempt was journaled before the call (it stays),
     * but NO definitive answer is recorded: the row stays SUBMITTED and the
     * fulfillment gate keeps the fail-closed posture until the
     * charge.refunded sync or a retried submission settles the truth.
     */
    @Test
    void refundPayment_channelThrow_keepsTheAttemptUnresolved() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_throw");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_throw");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        String derivedKey = "marketplace-refund-" + payment.getId() + "-0-400";
        when(pspChannel.createRemoteRefund(any(), any(), anyString()))
                .thenThrow(new RuntimeException("connection reset mid-flight"));

        assertThrows(RuntimeException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));

        // the attempt row exists (journaled before the call) but carries NO
        // definitive answer — neither rejection nor execution
        verify(refundOperationJournal).ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        verify(refundOperationJournal, org.mockito.Mockito.never()).markRejected(anyString());
        verify(refundOperationJournal, org.mockito.Mockito.never()).markExecuted(anyString(), anyString());
    }

    /**
     * F-001 follow-up round 10 (CodeRabbit, the early-refund Major) — the
     * reviewer's requested sequence: an EARLY refund (requested after
     * processIntent but BEFORE the capture — a PENDING payment, a
     * PROCESSING intent) is refused at the refundability door BEFORE any
     * durable attempt is journaled and before the provider is called: the
     * provider would reject the request as an exception (nothing to
     * refund), which never reaches the definitive-rejection recording and
     * would leave the attempt row SUBMITTED forever — blocking the order's
     * fulfillment after the capture lands. Then the capture lands, and the
     * SAME refund succeeds — no stale row in the way.
     */
    @Test
    void refundPayment_refusesTheUncapturedPaymentBeforeJournalingAnything() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.assignPspIntentId("pi_remote_early");
        Payment payment = Payment.create(intent.getId(), 5000L); // PENDING — not captured yet
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);

        // the early refund: refused at the door — nothing journaled, no provider call
        com.marketplace.shared.api.ConflictException thrown = assertThrows(
                com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));

        assertTrue(thrown.getMessage().contains("not refundable"));
        org.mockito.Mockito.verifyNoInteractions(refundOperationJournal);
        verify(pspChannel, org.mockito.Mockito.never()).createRemoteRefund(any(), any(), anyString());

        // the capture lands (the settlement's own marks) — the SAME refund now succeeds
        intent.markSucceeded();
        payment.markCompleted("ch_early");
        when(pspChannel.createRemoteRefund(eq("pi_remote_early"), eq(400L), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_early", "succeeded", 400L));

        Payment refunded = service(boundChannel).refundPayment(payment.getId(), 400L).payment();

        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, refunded.getStatus());
        assertEquals(400L, refunded.getRefundedAmountCents());
    }

    /**
     * F-001 follow-up round 10 (CodeRabbit, the re-submission Major) — the
     * reviewer's requested re-submission test: a REJECTED attempt retried
     * under the same key re-enters the journal BEFORE the provider call
     * (the REQUIRES_NEW journal call flips the stale REJECTED row back to
     * SUBMITTED — the provider may have deleted the old idempotency record
     * and would create a FRESH refund, so the new attempt's unknown fate
     * must not wear the old rejection's free pass). The pending answer
     * leaves the attempt unresolved, and the connection-throw retry leaves
     * it unknown — the definitive answers are recorded exactly once, for
     * the first rejection only.
     */
    @Test
    void refundPayment_resubmittedRejectedAttemptJourneysTheNewUnknownFate() {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_rej");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_rej");
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        String derivedKey = "marketplace-refund-" + payment.getId() + "-0-400";
        when(pspChannel.createRemoteRefund(eq("pi_remote_rej"), eq(400L), eq(derivedKey)))
                .thenReturn(new PspChannel.RemoteRefund("re_rej", "failed", 0L))
                .thenReturn(new PspChannel.RemoteRefund("re_rej2", "pending", 0L))
                .thenThrow(new RuntimeException("connection reset mid-flight"));

        // first attempt: the definitive rejection — journaled REJECTED, loud conflict
        assertThrows(com.marketplace.shared.api.ConflictException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));
        verify(refundOperationJournal).markRejected(derivedKey);

        // the retry: the journal is re-entered BEFORE the provider call (the
        // REJECTED row flips back to SUBMITTED inside that call), the pending
        // answer leaves the attempt unresolved — the gate blocks again
        Payment refunded = service(boundChannel).refundPayment(payment.getId(), 400L).payment();
        assertEquals(PaymentStatus.COMPLETED, refunded.getStatus());

        // the connection-throw retry: the journal is re-entered again, and
        // the unknown fate records NO definitive answer either way
        assertThrows(RuntimeException.class,
                () -> service(boundChannel).refundPayment(payment.getId(), 400L));

        // the journey's ordering: every provider call is preceded by its
        // journal entry, and the one definitive answer is the first rejection
        org.mockito.InOrder journey = org.mockito.Mockito.inOrder(refundOperationJournal, pspChannel);
        journey.verify(refundOperationJournal).ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        journey.verify(pspChannel).createRemoteRefund(eq("pi_remote_rej"), eq(400L), eq(derivedKey));
        journey.verify(refundOperationJournal).markRejected(derivedKey);
        journey.verify(refundOperationJournal).ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        journey.verify(pspChannel).createRemoteRefund(eq("pi_remote_rej"), eq(400L), eq(derivedKey));
        journey.verify(refundOperationJournal).ensureSubmitted(derivedKey, payment.getId(), 400L, 0L);
        journey.verify(pspChannel).createRemoteRefund(eq("pi_remote_rej"), eq(400L), eq(derivedKey));
        verify(refundOperationJournal, org.mockito.Mockito.times(1)).markRejected(derivedKey);
        verify(refundOperationJournal, org.mockito.Mockito.never()).markExecuted(anyString(), anyString());
    }

    /** CodeRabbit round 1: out-of-order webhooks (no delivery-order guarantee) must not regress the books. */
    @Test
    void handleStripeWebhook_chargeRefunded_outOfOrderSnapshot_isIgnored() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_17")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        intent.markProcessing();
        intent.markSucceeded();
        intent.markPartiallyRefunded(800L);
        Payment payment = Payment.create(intentId, 5000L);
        payment.markCompleted("ch_17");
        payment.markPartiallyRefunded(800L);
        // A stale event generated before the 800-cent refund: its snapshot
        // (300) predates the synced total and must not pull the books back.
        when(pspChannel.verifyWebhook("payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_17", "charge.refunded",
                        intentId, "pi_remote_17", new PspChannel.RefundSnapshot(300L)));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));

        boolean created = service(boundChannel).handleStripeWebhook("payload", "t=1,v1=sig");

        assertTrue(created);
        assertEquals(800L, payment.getRefundedAmountCents());
        assertEquals(Long.valueOf(800L), intent.getRefundedAmountCents());
        verify(intentRepository, never()).save(any());
    }

    /**
     * R10 — the recorder's inbox contract: the row is born RECEIVED carrying
     * the COMPLETE re-delivery contract — the raw provider payload, the
     * resolved intent id, the external (PSP) id, and the refund snapshot
     * amount — everything the recovery sweep needs to re-deliver the event
     * without the channel being bound.
     */
    @Test
    void handleStripeWebhook_recordsTheFullInboxContractAsReceived() {
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(webhookEventRepository.findByProviderAndEventId("stripe", "evt_inbox_1")).thenReturn(Optional.empty());
        when(webhookEventRepository.saveAndFlush(any(PaymentWebhookEvent.class)))
                .thenAnswer(inv -> inv.getArgument(0));
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        UUID intentId = intent.getId();
        intent.markProcessing();
        intent.markSucceeded();
        Payment payment = Payment.create(intentId, 5000L);
        payment.markCompleted("ch_inbox");
        when(pspChannel.verifyWebhook("raw_payload", "t=1,v1=sig"))
                .thenReturn(new PspChannel.VerifiedWebhook("evt_inbox_1", "charge.refunded",
                        intentId, "pi_remote_inbox", new PspChannel.RefundSnapshot(300L)));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));

        boolean created = service(boundChannel).handleStripeWebhook("raw_payload", "t=1,v1=sig");

        assertTrue(created);
        org.mockito.ArgumentCaptor<PaymentWebhookEvent> captor =
                org.mockito.ArgumentCaptor.forClass(PaymentWebhookEvent.class);
        verify(webhookEventRepository).saveAndFlush(captor.capture());
        PaymentWebhookEvent recorded = captor.getValue();
        assertEquals(WebhookProcessingState.RECEIVED, recorded.getProcessingState());
        assertEquals("raw_payload", recorded.getPayload());
        assertEquals(intentId, recorded.getPaymentIntentId());
        assertEquals("pi_remote_inbox", recorded.getExternalId());
        assertEquals(Long.valueOf(300L), recorded.getRefundAmountCents());
    }

    /** The retry contract: same request state ⇒ same key; advanced state ⇒ new key. */
    @Test
    void refundIdempotencyKey_isDeterministicPerState() {
        UUID paymentId = UUID.randomUUID();
        assertEquals(
                PaymentsService.refundIdempotencyKey(paymentId, 0L, 400L),
                PaymentsService.refundIdempotencyKey(paymentId, 0L, 400L));
        assertEquals("marketplace-refund-" + paymentId + "-0-full",
                PaymentsService.refundIdempotencyKey(paymentId, 0L, null));
        // A rolled-back retry re-derives the same key (0 state); the NEXT
        // distinct refund (state advanced to 400) derives a different one.
        assertNotEquals(
                PaymentsService.refundIdempotencyKey(paymentId, 0L, 400L),
                PaymentsService.refundIdempotencyKey(paymentId, 400L, 400L));
    }

    // ---- R1 (Wave 2): the booking-cancellation listener refunds through the ONE
    // (merge note, waves 2+4): the mocks below stub the R4 COLLECTED scoped search
    // (SUCCEEDED intents = money-carrying) — the unfiltered findByBookingId the R1
    // tests were written against was retired by wave 4's one-attempt invariant.
    // channel contract — no dual behaviors for one financial operation ----

    /**
     * R1's core regression: a booking cancellation refunding a remotely-charged
     * intent MUST create the remote refund (the pre-fix behavior marked the
     * local books REFUNDED while the provider never paid anyone back). The
     * full-refund key is derived from the request state exactly like the admin
     * path's — one contract, two callers.
     */
    @Test
    void autoRefundByBooking_linkedIntent_refundsThroughTheChannelOnceWithDerivedKey() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(bookingId, UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_a1");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_a1");
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intent.getId())).thenReturn(Optional.of(payment));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(eq("pi_remote_a1"), eq(null),
                eq("marketplace-refund-" + payment.getId() + "-0-full")))
                .thenReturn(new PspChannel.RemoteRefund("re_a1", "succeeded", 5000L));

        service(boundChannel).autoRefundByBooking(bookingId);

        // Exactly ONE remote refund, replay-key derived from the full-refund
        // request state (a listener retry re-derives the SAME key).
        verify(pspChannel, times(1)).createRemoteRefund(eq("pi_remote_a1"), eq(null), anyString());
        assertEquals(PaymentIntentStatus.REFUNDED, intent.getStatus());
        assertEquals(5000L, intent.getRefundedAmountCents());
        assertEquals(PaymentStatus.REFUNDED, payment.getStatus());
        assertEquals(5000L, payment.getRefundedAmountCents());
        verify(eventPublisher).publishEvent(
                new com.marketplace.shared.api.PaymentStateChangedEvent(intent.getId(), "REFUNDED"));
    }

    /**
     * The honesty guarantee (plan R1 point 3): a channel failure must NOT mark
     * the intent REFUNDED — the exception propagates to the listener's
     * {@code @Retry(name = "paymentProcessing")} wrapper and, failing that, to
     * Spring Modulith's Event Publication Registry, which re-delivers until
     * the channel heals. The local books keep the true money state throughout.
     */
    @Test
    void autoRefundByBooking_channelFailure_leavesIntentUnrefundedAndRetryable() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(bookingId, UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_a2");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_a2");
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intent.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(any(), any(), anyString()))
                .thenThrow(new PspChannelException("provider unreachable"));

        assertThrows(PspChannelException.class, () -> service(boundChannel).autoRefundByBooking(bookingId));

        // Not a single false book: the intent and payment keep their true
        // SUCCEEDED/COMPLETED state, and no REFUNDED event ever fires.
        assertEquals(PaymentIntentStatus.SUCCEEDED, intent.getStatus());
        assertEquals(PaymentStatus.COMPLETED, payment.getStatus());
        verify(intentRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    /**
     * A PENDING remote refund completes the listener cleanly: nothing is
     * falsely refunded, and the {@code charge.refunded} webhook (the async
     * safety net) finishes the books when the provider completes the refund.
     */
    @Test
    void autoRefundByBooking_pendingRemoteRefund_completesCleanlyAndWaitsForWebhook() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(bookingId, UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_a3");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_a3");
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intent.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        when(pspChannel.createRemoteRefund(any(), any(), anyString()))
                .thenReturn(new PspChannel.RemoteRefund("re_a3", "pending", 0L));

        service(boundChannel).autoRefundByBooking(bookingId);

        assertEquals(PaymentIntentStatus.SUCCEEDED, intent.getStatus());
        assertEquals(PaymentStatus.COMPLETED, payment.getStatus());
        verify(intentRepository, never()).save(any());
        verifyNoInteractions(eventPublisher);
    }

    /**
     * Channel bound but intent unlinked (internal/test money): the listener's
     * documented inert local path stays byte-compatible with the pre-R1
     * behavior — full local refund, no remote call.
     */
    @Test
    void autoRefundByBooking_unlinkedIntent_keepsTheInertLocalPath() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(bookingId, UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_a4");
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intent.getId())).thenReturn(Optional.of(payment));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);

        service(boundChannel).autoRefundByBooking(bookingId);

        verify(pspChannel, never()).createRemoteRefund(any(), any(), any());
        assertEquals(PaymentIntentStatus.REFUNDED, intent.getStatus());
        assertEquals(PaymentStatus.REFUNDED, payment.getStatus());
    }

    /**
     * The no-payment-row edge (never charged through settlement): the
     * intent-level terminal mark is the honest state — nothing to coordinate.
     */
    @Test
    void autoRefundByBooking_noPaymentRow_marksTheIntentLevelRefund() {
        UUID bookingId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(bookingId, UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intent.getId())).thenReturn(Optional.empty());
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);

        service(boundChannel).autoRefundByBooking(bookingId);

        // No payment row exists, so no remote coordination is derivable — the
        // intent's own terminal mark applies (the pre-R1 behavior preserved).
        verify(pspChannel, never()).createRemoteRefund(any(), any(), any());
        assertEquals(PaymentIntentStatus.REFUNDED, intent.getStatus());
    }
}
