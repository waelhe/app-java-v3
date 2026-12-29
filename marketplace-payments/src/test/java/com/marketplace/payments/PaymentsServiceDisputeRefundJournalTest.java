package com.marketplace.payments;

import com.marketplace.shared.api.BookingParticipantProvider;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Review round 1 (the payments trio — the dispute refund's frozen
 * operation): the durable journal's three guards, exercised through the
 * service's own refund path.
 *
 * <ul>
 *   <li><b>The amount freeze</b> — a re-approval carrying a DIFFERENT
 *       amount is rejected BEFORE any provider call: the operation's
 *       amount-less key would otherwise ride different params under the
 *       same key, which the provider's idempotency contract rejects
 *       outright, leaving the retry forever unable to complete.</li>
 *   <li><b>The executed-match</b> — after the rollback-then-webhook window
 *       (the remote refund executed; the resolve transaction rolled
 *       back), the retry returns the reconciled state: no cap re-application
 *       (the very cap that would reject the executed refund as an
 *       over-refund), no re-submission (the double-refund window after the
 *       provider's 24-hour idempotency-record expiry). Review round 2: the
 *       ONLY execution proof is the operation's own EXECUTED record (the
 *       provider's success answer for THIS operation, with the remote
 *       refund's identity) — never the books' cumulative arithmetic, which
 *       an INDEPENDENT refund of the same or a larger amount satisfies
 *       just as well while this operation never sent.</li>
 *   <li><b>The first submission</b> — the journal row is born with the
 *       amount and the books baseline, and the provider's success answer
 *       records the remote refund's identity (EXECUTED) — the durable
 *       local identity that does not expire.</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
class PaymentsServiceDisputeRefundJournalTest {

    @Mock
    private PaymentIntentRepository intentRepository;
    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private PaymentWebhookEventRepository webhookEventRepository;
    @Mock
    private org.springframework.context.ApplicationEventPublisher eventPublisher;
    @Mock
    private CurrentUserProvider currentUserProvider;
    @Mock
    private BookingParticipantProvider bookingParticipantProvider;
    @Mock
    private PaymentWebhookSecurity webhookSecurity;
    @Mock
    private PaymentRefundOperationRepository journalRepository;

    @SuppressWarnings("unchecked")
    private final ObjectProvider<PspChannel> boundChannel = mock(ObjectProvider.class);
    @Mock
    private PspChannel pspChannel;

    private PaymentsService service() {
        // The journal is built HERE, never in a field initializer: Mockito
        // injects @Mock fields only after field initializers ran, so a
        // field-built journal captured a null repository (CI round 2,
        // measured 2026-10-28 — the NPE at ensureSubmitted line 45).
        WebhookEventRecorder recorder = new WebhookEventRecorder(webhookEventRepository);
        return new PaymentsService(
                intentRepository, paymentRepository, webhookEventRepository, eventPublisher,
                currentUserProvider, bookingParticipantProvider, webhookSecurity, recorder,
                new PaymentIntentSettlementService(intentRepository, paymentRepository, eventPublisher, recorder),
                new SettlementEligibilityService(mock(com.marketplace.shared.api.LedgerReadPort.class),
                        intentRepository, bookingParticipantProvider),
                boundChannel, new CommissionProperties(java.math.BigDecimal.valueOf(0.10)),
                new PaymentRefundOperationJournal(journalRepository));
    }

    /** A collected payment of 5000 with the given cumulative refunded total. */
    private final java.util.concurrent.atomic.AtomicReference<PaymentIntent> collectedPaymentIntent =
            new java.util.concurrent.atomic.AtomicReference<>();

    private Payment collectedPayment(long refundedSoFar) {
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        collectedPaymentIntent.set(intent);
        intent.markProcessing();
        intent.markSucceeded();
        intent.assignPspIntentId("pi_remote_dispute");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_dispute");
        if (refundedSoFar > 0) {
            payment.markPartiallyRefunded(refundedSoFar);
            intent.markPartiallyRefunded(refundedSoFar);
        }
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        return payment;
    }

    /**
     * Stub only the live-read path, which asks for the payment by intent id
     * and re-reads the intent through {@code getIntent}'s UNLOCKED
     * findById (the #828 x main union seam, 2026-12-29: refundPayment's own
     * intent load is the LOCKED findByIdForUpdate in the collectedPayment
     * helper, while the live-read refresh through syncRemoteRefund reads
     * the intent unlocked). Lenient because only the live-read tests reach
     * this path — the pre-read and mismatch-rejection tests never do.
     */
    private void stubPaymentLookupForLiveRead(Payment payment) {
        when(paymentRepository.findByPaymentIntentId(payment.getPaymentIntentId()))
                .thenReturn(Optional.of(payment));
        // Null-guarded: the caller may have built its payment outside
        // collectedPayment (the door test's own inline intent) — the
        // unlocked stub is only meaningful when the intent is known.
        PaymentIntent intent = collectedPaymentIntent.get();
        if (intent != null) {
            org.mockito.Mockito.lenient()
                    .when(intentRepository.findById(payment.getPaymentIntentId()))
                    .thenReturn(Optional.of(intent));
        }
    }

    private static String disputeKey(UUID paymentId, UUID disputeId) {
        return "marketplace-refund-" + paymentId + "-dispute-" + disputeId;
    }

    @Test
    void aDifferentAmountIsRejectedBeforeTheProviderCall_TheOperationFrozeAtFirstSubmission() {
        UUID disputeId = UUID.randomUUID();
        Payment payment = collectedPayment(0L);
        // the journal already froze the FIRST submission's amount (3000)
        PaymentRefundOperation frozen =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(frozen));

        // the re-approval carries 3500 — a different decision must be
        // rejected explicitly, never re-ridden under the same key
        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3500L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("froze its amount")
                .hasMessageContaining("3000");

        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
    }

    @Test
    void theExecutedOperationRejectsThePreSyncRetry_TheBooksStillCarryTheRolledBackState() {
        // CodeRabbit (2026-10-28, the c62bdab9 review round): the rollback-
        // then-retry window BEFORE the webhook. The EXECUTED record survived
        // the resolve rollback (REQUIRES_NEW by construction), the books did
        // not — returning them would hand the caller the pre-refund amounts
        // and the dispute would resolve against numbers the provider already
        // moved past. The books-sync gate holds the answer with the
        // NON-retryable ConflictException — review round 2 on #741's part
        // 4 (2026-10-29) measured that an in-process retryable type is
        // architecturally void on this path (the refund runs synchronously
        // inside the caller's transaction: the first throw marks the
        // shared transaction rollback-only and the attempts re-read the
        // caller's first-level cache), so the wait's retry vehicle is the
        // caller's FRESH re-invocation, which the 409 message prescribes.
        // CodeRabbit round 16 (the retry-vehicle separation): this intent is
        // channel-backed (pi_remote_dispute), so its wait rides the
        // provider's own live cumulative — the unexposed cumulative answers
        // the provider-total wording (the null-cumulative twin's own
        // contract), never the webhook vehicle.
        UUID disputeId = UUID.randomUUID();
        Payment payment = collectedPayment(0L);
        // the live read must find the payment row: the false verdict then
        // comes from the unexposed cumulative itself, not a missing row
        when(paymentRepository.findByPaymentIntentId(payment.getPaymentIntentId()))
                .thenReturn(Optional.of(payment));
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_prior");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));

        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("has not reached the required amount yet")
                .hasMessageContaining("re_dispute_prior");
        verify(pspChannel).readRemoteRefundTotalCents("pi_remote_dispute");

        // nothing is re-submitted and the journal is untouched — the
        // operation is already answered by its EXECUTED record
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
        verify(journalRepository, never()).save(any(PaymentRefundOperation.class));
    }

    @Test
    void theExecutedOperationReturnsTheReconciledState_NoCapReApplication_NoResubmission() {
        UUID disputeId = UUID.randomUUID();
        // the rollback-then-webhook window: the refund executed remotely
        // (the journal's EXECUTED record is the proof — review round 2),
        // the charge.refunded webhook synced the books to 3000, the dispute
        // is still OPEN — the pre-fix cap check (3000 + 3000 > 5000) would
        // reject the very refund that already executed
        Payment payment = collectedPayment(3000L);
        stubPaymentLookupForLiveRead(payment);
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_prior");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));
        when(pspChannel.readRemoteRefundTotalCents("pi_remote_dispute")).thenReturn(3000L);

        PaymentsService.RefundedPayment refunded = service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId));

        // the reconciled current state answers; nothing is re-submitted
        assertThat(refunded.payment().getRefundedAmountCents()).isEqualTo(3000L);
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
        // and the journal is not re-marked either — the operation is already
        // answered by its EXECUTED record
        verify(journalRepository, never()).save(any(PaymentRefundOperation.class));
    }

    /**
     * CodeRabbit round 13 follow-up (the deliberate failure surface): the
     * dispute re-completion's live grounding read FAILS — the books'
     * arithmetic alone passed (3000 >= 0 + 3000), but the gate must NOT
     * answer on it (an independent refund can saturate the arithmetic while
     * this operation's money is not in the books), and the raw
     * PspChannelException must NOT escape refundPayment as an undefined 500.
     * The surface is the house 503 SERVICE_UNAVAILABLE: the message states
     * the operation is EXECUTED and durable, that the reconciled answer
     * stands on the provider's live cumulative — never the arithmetic alone
     * — and prescribes the retry vehicle (the caller's fresh re-invocation,
     * the same vehicle the books-sync wait's 409 prescribes). Nothing
     * re-submits, nothing re-marks.
     */
    @Test
    void aFailedLiveGroundingRead_surfacesTheDeliberate503_neverTheArithmeticNorARaw500() {
        UUID disputeId = UUID.randomUUID();
        // the books' arithmetic alone passes: 3000 >= 0 + 3000
        Payment payment = collectedPayment(3000L);
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_prior");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));
        // the live grounding read FAILS — a transient provider outage
        when(pspChannel.readRemoteRefundTotalCents("pi_remote_dispute"))
                .thenThrow(new PspChannelException("Stripe charge listing failed (simulated outage)"));

        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ServiceUnavailableException.class)
                .hasMessageContaining("EXECUTED and durable")
                .hasMessageContaining("re_dispute_prior")
                .hasMessageContaining("live books-grounding read failed")
                .hasMessageContaining("never the books' arithmetic alone")
                .hasMessageContaining("retry the resolution");

        // the gate held: no re-submission, no re-marking — the EXECUTED
        // record stays the operation's own execution fact
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
        verify(journalRepository, never()).save(any(PaymentRefundOperation.class));
    }

    @Test
    void anExecutedOperationWithNoLiveCumulativeDoesNotUseAlreadySyncedBooks() {
        UUID disputeId = UUID.randomUUID();
        // Local books already show the frozen amount, but this configured
        // provider channel cannot expose a charge-backed cumulative. The
        // local total may include an independent refund, so it is not proof
        // that this EXECUTED operation's money reached the ledger.
        Payment payment = collectedPayment(3000L);
        stubPaymentLookupForLiveRead(payment);
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_prior");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));
        when(pspChannel.readRemoteRefundTotalCents("pi_remote_dispute")).thenReturn(null);

        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("has not reached the required amount yet");

        verify(pspChannel).readRemoteRefundTotalCents("pi_remote_dispute");
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
        verify(journalRepository, never()).save(any(PaymentRefundOperation.class));
    }

    @Test
    void anExecutedOperationRejectsALiveCumulativeThatDoesNotCoverItsFrozenAmount() {
        UUID disputeId = UUID.randomUUID();
        // The local books already meet the amount threshold, but the live PSP
        // cumulative does not; stale local arithmetic cannot close the dispute.
        Payment payment = collectedPayment(3000L);
        stubPaymentLookupForLiveRead(payment);
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_prior");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));
        when(pspChannel.readRemoteRefundTotalCents("pi_remote_dispute")).thenReturn(2500L);

        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("has not reached the required amount yet");

        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
    }

    @Test
    void aSubmittedOperationIsNotExecutedByTheBooksAlone() {
        // Review round 2, the executed-proof finding: a SUBMITTED operation
        // (its submission never reached a provider success) whose books
        // baseline was passed by an INDEPENDENT refund of the same amount
        // must NOT be treated as executed — the round-1 arithmetic would
        // return a successful outcome here and close the dispute without
        // its refund ever executing. The honest answer is the loud cap
        // conflict: the frozen 3000 against books already at 3000 cannot
        // be re-applied, and no re-submission happens.
        UUID disputeId = UUID.randomUUID();
        Payment payment = collectedPayment(3000L);
        PaymentRefundOperation submitted =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(submitted));

        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("exceeds");
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
    }

    @Test
    void anOverCapFirstRequestFreezesNothing_TheCorrectedAmountStillCan() {
        // Review round 2, the freeze-order finding: the round-1 order froze
        // whatever the FIRST request carried — including an over-cap amount
        // — in its own REQUIRES_NEW transaction before the cap check
        // rejected it; the admin's corrected amount then hit the frozen-
        // amount rejection and the dispute could never refund. The freeze
        // now lands only on the first VALID submission.
        UUID disputeId = UUID.randomUUID();
        Payment payment = collectedPayment(0L);
        String key = disputeKey(payment.getId(), disputeId);
        java.util.Map<String, PaymentRefundOperation> store = new java.util.HashMap<>();
        when(journalRepository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0, String.class))));
        when(journalRepository.save(any(PaymentRefundOperation.class)))
                .thenAnswer(inv -> {
                    PaymentRefundOperation operation = inv.getArgument(0);
                    store.put(operation.getIdempotencyKey(), operation);
                    return operation;
                });

        // the over-cap first submission: rejected by the cap, and NOTHING
        // is journaled — the record stays clean for the corrected decision
        assertThatThrownBy(() -> service().refundPayment(payment.getId(), 6000L,
                PaymentsService.StableRefundScope.forDispute(disputeId)))
                .isInstanceOf(com.marketplace.shared.api.ConflictException.class)
                .hasMessageContaining("exceeds");
        assertThat(store).as("the over-cap request froze nothing").isEmpty();

        // the corrected amount proceeds on the SAME dispute: the first
        // VALID submission freezes, the provider answers, the operation is
        // recorded EXECUTED with the remote identity
        when(pspChannel.createRemoteRefund(eq("pi_remote_dispute"), eq(3000L), eq(key)))
                .thenReturn(new PspChannel.RemoteRefund("re_dispute_fix", "succeeded", 3000L));
        PaymentsService.RefundedPayment refunded = service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId));
        assertThat(refunded.payment().getRefundedAmountCents()).isEqualTo(3000L);
        PaymentRefundOperation operation = store.get(key);
        assertThat(operation).isNotNull();
        assertThat(operation.getAmountCents()).isEqualTo(3000L);
        assertThat(operation.getStatus()).isEqualTo("EXECUTED");
        assertThat(operation.getRemoteRefundId()).isEqualTo("re_dispute_fix");
    }

    @Test
    void theFirstSubmissionIsJournaledAndTheProviderAnswerRecordsTheRemoteIdentity() {
        UUID disputeId = UUID.randomUUID();
        Payment payment = collectedPayment(0L);
        String key = disputeKey(payment.getId(), disputeId);
        // a store-backed repository: the journal's own find-or-create and
        // its EXECUTED marking ride the SAME instance, exactly as the
        // managed-entity dirty-check flush would in production
        java.util.Map<String, PaymentRefundOperation> store = new java.util.HashMap<>();
        when(journalRepository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0, String.class))));
        when(journalRepository.save(any(PaymentRefundOperation.class)))
                .thenAnswer(inv -> {
                    PaymentRefundOperation operation = inv.getArgument(0);
                    store.put(operation.getIdempotencyKey(), operation);
                    return operation;
                });
        when(pspChannel.createRemoteRefund(eq("pi_remote_dispute"), eq(3000L), eq(key)))
                .thenReturn(new PspChannel.RemoteRefund("re_dispute_1", "succeeded", 3000L));

        PaymentsService.RefundedPayment refunded = service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId));

        // the provider call carried the dispute-scoped key with the amount
        verify(pspChannel).createRemoteRefund(eq("pi_remote_dispute"), eq(3000L), eq(key));
        assertThat(refunded.payment().getRefundedAmountCents()).isEqualTo(3000L);

        // the journal: born at submission (amount + books baseline)…
        PaymentRefundOperation operation = store.get(key);
        assertThat(operation).isNotNull();
        assertThat(operation.getAmountCents()).isEqualTo(3000L);
        assertThat(operation.getBooksAtSubmitCents()).isEqualTo(0L);
        // …and marked EXECUTED with the remote refund's identity
        assertThat(operation.getStatus()).describedAs("the provider answer marks EXECUTED")
                .isEqualTo("EXECUTED");
        assertThat(operation.getRemoteRefundId()).isEqualTo("re_dispute_1");
    }
    /**
     * F-001 follow-up round 11 (CodeRabbit, the reconciled-dispute Major) —
     * the reviewer's exact sequence: an executed dispute refund whose books
     * synced all the way to the payment's REFUNDED terminal (the full refund
     * executed remotely and landed), then the dispute's retry with the
     * explicit frozen amount. The round-10 refundability door sat BEFORE the
     * executed-reconciled answer and rejected the REFUNDED payment at the
     * door — the dispute could never complete its own resolution. The door
     * now sits AFTER the answer: the reconciled terminal truth arrives with
     * no exception, no re-submission, and no journal write.
     */
    @Test
    void aFullyRefundedPaymentStillReceivesTheExecutedDisputeAnswer_TheDoorCannotBlockTheTruth() {
        UUID disputeId = UUID.randomUUID();
        PaymentIntent intent = PaymentIntent.create(UUID.randomUUID(), UUID.randomUUID(), 5000L, null, null, null);
        intent.markProcessing();
        intent.markSucceeded();
        intent.markRefunded();
        intent.assignPspIntentId("pi_remote_full");
        Payment payment = Payment.create(intent.getId(), 5000L);
        payment.markCompleted("ch_full");
        payment.markRefunded(); // 5000/5000 — the books reached the terminal
        when(intentRepository.findByIdForUpdate(intent.getId())).thenReturn(Optional.of(intent));
        when(paymentRepository.findById(payment.getId())).thenReturn(Optional.of(payment));
        when(boundChannel.getIfAvailable()).thenReturn(pspChannel);
        // The #828 x main union seam (2026-12-29): the ride live-grounds the
        // reconciled answer (an ANSWERED read is the only authority that this
        // operation's money is in the books) — the provider's cumulative
        // answers the full refund the books already reached, and the
        // books-sync re-read rides the live-read path's own stubs.
        when(pspChannel.readRemoteRefundTotalCents("pi_remote_full")).thenReturn(5000L);
        collectedPaymentIntent.set(intent); // the helper's unlocked read stub
        stubPaymentLookupForLiveRead(payment);
        PaymentRefundOperation executed =
                new PaymentRefundOperation(disputeKey(payment.getId(), disputeId), payment.getId(), 3000L, 0L);
        executed.markExecuted("re_dispute_full");
        when(journalRepository.findById(disputeKey(payment.getId(), disputeId)))
                .thenReturn(Optional.of(executed));

        PaymentsService.RefundedPayment refunded = service().refundPayment(payment.getId(), 3000L,
                PaymentsService.StableRefundScope.forDispute(disputeId));

        // the reconciled terminal truth answers — the refundability door
        // never fired, the provider was never called, the journal untouched
        assertThat(refunded.payment().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
        assertThat(refunded.payment().getRefundedAmountCents()).isEqualTo(5000L);
        verify(pspChannel, never()).createRemoteRefund(anyString(), any(), anyString());
        verify(journalRepository, never()).save(any(PaymentRefundOperation.class));
    }

    /**
     * F-001 follow-up round 10 (CodeRabbit, the re-submission Major) — the
     * journal's flip mechanics, proven through the REAL journal: a
     * re-submission under a REJECTED key flips the row back to SUBMITTED
     * (the new attempt's unknown fate must never wear the stale rejection's
     * free pass — the provider may have deleted the old idempotency record
     * and would create a FRESH refund), while an EXECUTED row is never
     * flipped (the executed truth is final and the books predicate governs
     * it). The REQUIRES_NEW journal call commits the flip BEFORE the
     * re-submission's provider call — exactly the ordering the service's
     * InOrder test pins.
     */
    @Test
    void ensureSubmitted_flipsARejectedAttemptBackToSubmittedAndPreservesTheExecutedTruth() {
        UUID paymentId = UUID.randomUUID();
        // store-backed findById only: both rows are pre-seeded, and the flip
        // path never creates a row — so no save stub (strict stubs would flag
        // an unconsumed one)
        java.util.Map<String, PaymentRefundOperation> store = new java.util.HashMap<>();
        when(journalRepository.findById(anyString()))
                .thenAnswer(inv -> Optional.ofNullable(store.get(inv.getArgument(0, String.class))));
        PaymentRefundOperationJournal journal = new PaymentRefundOperationJournal(journalRepository);

        // a definitively rejected attempt (round 9's mark)…
        PaymentRefundOperation rejected = new PaymentRefundOperation("key-flip", paymentId, 400L, 0L);
        rejected.markRejected();
        store.put("key-flip", rejected);

        // …re-submitted: the journal flips it back to SUBMITTED — the new
        // attempt is in flight and its fate is unknown until the provider
        // answers (a pending or errored re-submission blocks the gate again)
        PaymentRefundOperation resubmitted = journal.ensureSubmitted("key-flip", paymentId, 400L, 0L);
        assertThat(resubmitted.getStatus()).describedAs("the re-submission flips REJECTED back to SUBMITTED")
                .isEqualTo("SUBMITTED");
        assertThat(resubmitted.getAmountCents()).describedAs("the frozen amount survives the flip")
                .isEqualTo(400L);
        assertThat(resubmitted.getBooksAtSubmitCents()).isEqualTo(0L);

        // an EXECUTED row is never flipped — the executed truth is final
        PaymentRefundOperation executed = new PaymentRefundOperation("key-exec", paymentId, 400L, 0L);
        executed.markExecuted("re_exec");
        store.put("key-exec", executed);

        PaymentRefundOperation stillExecuted = journal.ensureSubmitted("key-exec", paymentId, 400L, 0L);
        assertThat(stillExecuted.getStatus()).describedAs("the executed truth is never flipped")
                .isEqualTo("EXECUTED");
        assertThat(stillExecuted.getRemoteRefundId()).isEqualTo("re_exec");
    }

}
