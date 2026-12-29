package com.marketplace.payments.spi;

import com.marketplace.payments.Payment;
import com.marketplace.payments.PaymentIntent;
import com.marketplace.payments.PaymentIntentRepository;
import com.marketplace.payments.PaymentRefundOperation;
import com.marketplace.payments.PaymentRefundOperationRepository;
import com.marketplace.payments.PaymentRepository;
import com.marketplace.payments.PaymentStatus;
import com.marketplace.shared.api.PaymentIntentDetails;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Component
@Transactional(readOnly = true)
public class PaymentIntentLookupAdapter implements PaymentIntentLookupPort {

    /**
     * Row 41 (agent findings 2026-10-26T13:11): the checkout leg's payment
     * proof — the settled family is exactly the collected-money family the
     * order auto-refund edge switches on (SUCCEEDED and the refunded
     * states that imply the money landed). CANCELLATION_PENDING is
     * deliberately OUT: the remote capture may still win or lose that
     * race — it is not verified payment yet.
     */
    private static final java.util.Set<com.marketplace.payments.PaymentIntentStatus> SETTLED =
            java.util.EnumSet.of(
                    com.marketplace.payments.PaymentIntentStatus.SUCCEEDED,
                    com.marketplace.payments.PaymentIntentStatus.PARTIALLY_REFUNDED,
                    com.marketplace.payments.PaymentIntentStatus.REFUNDED);

    private final PaymentIntentRepository paymentIntentRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentRefundOperationRepository refundOperationRepository;

    public PaymentIntentLookupAdapter(PaymentIntentRepository paymentIntentRepository,
                                       PaymentRepository paymentRepository,
                                       PaymentRefundOperationRepository refundOperationRepository) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.paymentRepository = paymentRepository;
        this.refundOperationRepository = refundOperationRepository;
    }

    @Override
    public Optional<PaymentIntentDetails> findById(UUID paymentIntentId) {
        return paymentIntentRepository.findById(paymentIntentId).map(PaymentIntentLookupAdapter::toDetails);
    }

    @Override
    public List<PaymentIntentDetails> findAllById(Collection<UUID> paymentIntentIds) {
        // The V229 reconciliation's batch read (CodeRabbit round 1 on #630,
        // verified real): one repository round trip for the whole window —
        // JpaRepository.findAllById is the standard batch by primary key.
        return paymentIntentRepository.findAllById(paymentIntentIds).stream()
                .map(PaymentIntentLookupAdapter::toDetails)
                .toList();
    }

    @Override
    public boolean isOrderPayableSettled(UUID orderId) {
        return paymentIntentRepository.findByOrderId(orderId)
                .map(intent -> SETTLED.contains(intent.getStatus()))
                .orElse(false);
    }

    /**
     * F-002 + the CodeRabbit review's TOCTOU Major: the locked twin of the
     * settled read — the SAME settled family, but under the intent row's
     * PESSIMISTIC_WRITE lock, so the unpaid-order sweep's cancel edge
     * serializes with a concurrently landing payment settlement on the
     * SAME row (settlement first → settled true → the sweep refuses;
     * sweep first → the settlement waits and lands on the CANCELLED
     * order — the pre-existing late-capture flow). The class-level
     * transaction joins the CALLER's edge transaction (the F-001
     * {@code isOrderPaymentCapturedForUpdate} twin's own semantics), so
     * the lock rides the caller's commit.
     */
    @Override
    public boolean isOrderPayableSettledForUpdate(UUID orderId) {
        return paymentIntentRepository.findByOrderIdForUpdate(orderId)
                .map(intent -> SETTLED.contains(intent.getStatus()))
                .orElse(false);
    }

    @Override
    public boolean isOrderPaymentCaptured(UUID orderId) {
        // F-001: the merchant fulfillment edge accepts only the CURRENT
        // SUCCEEDED state — a refunded payment proves money landed once,
        // not that the buyer's money is captured now.
        return paymentIntentRepository.findByOrderId(orderId)
                .map(intent -> intent.getStatus() == com.marketplace.payments.PaymentIntentStatus.SUCCEEDED)
                .orElse(false);
    }

    /**
     * F-001 follow-up (CodeRabbit full review, Major): the serialized
     * captured-read — the same SUCCEEDED-only truth as
     * {@link #isOrderPaymentCaptured}, read under the intent row's
     * PESSIMISTIC_WRITE lock, so a concurrent refund's intent UPDATE
     * serializes against the fulfillment edge's money check (the lock
     * lives until the surrounding fulfillment transaction commits: an
     * in-flight refund either committed first — and this read answers
     * the refunded truth — or waits and lands on the FULFILLED order).
     *
     * <p>F-001 follow-up (CodeRabbit round 8, the partial-failure Major):
     * the gate's SECOND truth. The locked read serializes against the
     * refund's own transaction, but a SUCCEEDED row can still be a
     * ROLLBACK ARTIFACT — the remote refund executed at the provider,
     * then the refund's local transaction died (the books write, the
     * caller's own writes, a crash) and unwrote every local mark while
     * the row lock dissolved with it. The attempt journal closes that
     * window from OUTSIDE the transaction: every scope's refund is
     * recorded in its own REQUIRES_NEW transaction BEFORE the provider
     * call (surviving the rollback by construction), and while any
     * recorded attempt's refund is NOT reflected in the local books —
     * pending at the provider, or executed remotely but rolled back
     * locally — the money's fate is not settled, so "captured" is not
     * proven and this read answers false. The gate's own lock
     * guarantees the journal read observes committed state: the refund's
     * outer transaction (holding the intent lock through its end) has
     * ended before this locked read answers, and the journal row was
     * committed before that end. The truth stays closed until the
     * charge.refunded webhook sync (the async safety net) or a retried
     * submission lands the books — the fail-closed posture the review
     * prescribed. Refunding an already-fulfilled order stays legal
     * (the legitimate fulfill-then-refund flow): the gate is only the
     * fulfill edge's answer, never a refund veto.</p>
     */
    @Override
    public boolean isOrderPaymentCapturedForUpdate(UUID orderId) {
        return paymentIntentRepository.findByOrderIdForUpdate(orderId)
                .map(intent -> intent.getStatus() == com.marketplace.payments.PaymentIntentStatus.SUCCEEDED
                        && noUnresolvedRefundAttempt(intent))
                .orElse(false);
    }

    /**
     * The partial-failure window's second truth: true when every recorded
     * refund attempt for the intent's payment is reflected in the local
     * books — the SAME books-synced predicate the dispute path's own
     * reconciled-answer gate uses, generalized to the fulfill edge. An
     * intent with no payment row was never charged through settlement —
     * no remote refund could exist, so nothing is unresolved.
     */
    private boolean noUnresolvedRefundAttempt(PaymentIntent intent) {
        return paymentRepository.findByPaymentIntentId(intent.getId())
                .map(payment -> refundOperationRepository
                        .findByPaymentIdIn(List.of(payment.getId())).stream()
                        .allMatch(operation -> reflectedInBooks(operation, payment)))
                .orElse(true);
    }

    /**
     * A recorded refund attempt is reflected in the books when the local
     * cumulative reached the attempt's frozen baseline plus its amount
     * (the dispute gate's own booksSynced test, verbatim), and a full
     * refund ({@code null} amount) when the payment reached REFUNDED.
     *
     * <p>F-001 follow-up round 9 (CodeRabbit, the definitive-rejection
     * Major): an attempt the provider DEFINITIVELY rejected
     * ({@code REJECTED}) is resolved-negative — the money never moved and
     * never will under that key, so it is excluded from the unresolved
     * check entirely. The two halves of the asymmetry the review
     * prescribed: a pending or unknown-fate attempt ({@code SUBMITTED})
     * and an executed-but-unreflected one keep blocking (the fail-closed
     * partial-failure posture), while the provider's definitive negative
     * answer never keeps a paid order blocked. A later successful retry
     * under the same key overwrites REJECTED with EXECUTED, and then the
     * books predicate governs again.</p>
     */
    private static boolean reflectedInBooks(PaymentRefundOperation operation, Payment payment) {
        if ("REJECTED".equals(operation.getStatus())) {
            return true;
        }
        return operation.getAmountCents() == null
                ? payment.getStatus() == PaymentStatus.REFUNDED
                : payment.getRefundedAmountCents()
                        >= operation.getBooksAtSubmitCents() + operation.getAmountCents();
    }
    private static PaymentIntentDetails toDetails(PaymentIntent i) {
        return new PaymentIntentDetails(i.getId(), i.getBookingId(), i.getConsumerId(), i.getAdCampaignId(),
                i.getStatus().name(), i.getOrigin(), i.getAmountCents(), i.getCurrency(), i.getOrderId(),
                i.getLoanId(), i.getCommissionRate(), i.getDeliveryRequestId(), i.getRefundedAmountCents());
    }
}
