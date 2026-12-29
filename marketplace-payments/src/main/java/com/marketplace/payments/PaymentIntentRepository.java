package com.marketplace.payments;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.history.RevisionRepository;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.Optional;
import java.util.UUID;

public interface PaymentIntentRepository extends JpaRepository<PaymentIntent, UUID>, JpaSpecificationExecutor<PaymentIntent>, RevisionRepository<PaymentIntent, UUID, Integer> {

    Optional<PaymentIntent> findByIdempotencyKey(String idempotencyKey);

    /**
     * R4 (comprehensive-review-ar-fix plan §4/R4): the deterministic
     * per-booking intent search, scoped by status and ordered by the total
     * order {@code (createdAt, id)} DESC. The pre-fix unfiltered
     * {@code findByBookingId} returned an ARBITRARY row once the R4 defect
     * let several intents coexist for one booking (and would throw a
     * non-unique result once two rows race) — no unfiltered search on
     * {@code booking_id} remains. Callers scope their own contract:
     * the collectible attempt
     * ({@link PaymentIntentStatus#COLLECTIBLE}), the money-carrying
     * attempt for the financial/refund paths
     * ({@link PaymentIntentStatus#COLLECTED}).
     */
    Optional<PaymentIntent> findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
            UUID bookingId, Collection<PaymentIntentStatus> statuses);

    /**
     * R4: the creation guard's blocking search — the latest live row whose
     * status is NOT in the given retryable states. A row found here blocks
     * a fresh attempt: the plan's model is "a new intent for the booking
     * only after the previous FAILED or was CANCELLED", so both a live
     * collectible attempt AND a collected row (SUCCEEDED et al — the
     * booking is paid) reject the creation. The guard is the friendly
     * failure; the partial unique index {@code uq_payment_intents_one_active_attempt}
     * (V81) is the concurrency backstop for the race past it.
     */
    Optional<PaymentIntent> findFirstByBookingIdAndStatusNotInOrderByCreatedAtDescIdDesc(
            UUID bookingId, Collection<PaymentIntentStatus> statuses);

    /** Resolves a local intent from the remote PSP intent id (webhook path, V33). */
    Optional<PaymentIntent> findByPspIntentId(String pspIntentId);

    /**
     * Stage 6 (ADR-0002): the order's intent — the V184
     * {@code payment_intents_order_id_unique} constraint guarantees at most
     * one row per order, so the Optional is the whole truth (no
     * arbitrary-row hazard like the R4 booking lesson).
     */
    Optional<PaymentIntent> findByOrderId(UUID orderId);

    /**
     * F-002 + the CodeRabbit review's TOCTOU Major: the order's intent row
     * under a PESSIMISTIC_WRITE lock — the sweep's serialized money read.
     * The unpaid-order sweep's cancel edge holds the ORDER row lock and
     * then reads the settled fact HERE: a payment settlement's intent
     * UPDATE (the confirm path) serializes on this same row lock, so the
     * sweep can never cancel an order whose money landed between its
     * unlocked pre-read and the cancellation edge.
     *
     * <p>     * F-001 follow-up (CodeRabbit full review on the fulfill gate, Major):
     * the order's intent under the row's PESSIMISTIC_WRITE lock — the
     * serialized captured-read the fulfillment edge rides. A concurrent
     * refund ({@code OrderReturnsService.complete} → the refund port → the
     * intent's UPDATE takes this same row lock) serializes against this
     * read: the in-flight refund commits first → this read observes the
     * refunded state and fulfillment refuses; the in-flight fulfillment
     * commits first → the refund's UPDATE waits and lands on the FULFILLED
     * order (the legitimate fulfill-then-RMA flow). The pre-fix plain read
     * could sail past a refund that committed between the check and the
     * order's save — goods shipped on refunded money.</p>
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from PaymentIntent i where i.orderId = :orderId")
    Optional<PaymentIntent> findByOrderIdForUpdate(@Param("orderId") UUID orderId);

    /**
     * F-001 follow-up (CodeRabbit full review on the refund leg, Minor):
     * the intent row by primary key under the SAME PESSIMISTIC_WRITE lock
     * the fulfillment gate rides — the refund path's own serialization
     * half. {@code PaymentsService.refundPayment} loads the intent here,
     * BEFORE the provider call, and the surrounding transaction holds the
     * row lock through the remote refund and the local books write: the
     * provider-call window (remote money already returned, local row still
     * SUCCEEDED) is exactly where the pre-fix plain read let the
     * fulfillment gate's locked read pass on stale capture truth and ship
     * goods on refunded money. With both halves under one lock, either the
     * refund commits first and the gate answers the refunded truth, or the
     * gate commits first and the refund lands on the FULFILLED order (the
     * legitimate fulfill-then-refund order — the money was captured at
     * fulfillment time).
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select i from PaymentIntent i where i.id = :id")
    Optional<PaymentIntent> findByIdForUpdate(@Param("id") UUID id);

    /**
     * Stage 8 (ADR-0004): the loan's intent — the V200
     * {@code payment_intents_loan_id_unique} constraint guarantees at most
     * one row per loan (the {@code findByOrderId} twin verbatim).
     */
    Optional<PaymentIntent> findByLoanId(UUID loanId);

    Optional<PaymentIntent> findByDeliveryRequestId(UUID deliveryRequestId);

    Page<PaymentIntentSummaryView> findAllSummariesBy(Pageable pageable);
}

