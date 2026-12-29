package com.marketplace.orders;

import jakarta.persistence.LockModeType;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * The V230 RMA lifecycle's aggregate repository (the governing one-interface-
 * per-file public-repository law: Spring Data's dynamic proxy cannot carry a
 * package-private interface across the packaged application's split class
 * loading — the measured #624/#628 boot failure «non-public interface is not
 * defined by the given loader», this branch's Full Integration red).
 */
public interface OrderReturnRepository extends JpaRepository<OrderReturn, UUID> {

    Optional<OrderReturn> findById(UUID id);

    /**
     * The completion edge's serialization lock (the review's Major finding):
     * two concurrent completes of the same return must not both observe the
     * pre-terminal state and both reach the refund port — the row lock
     * makes the second complete wait, then find COMPLETED and no-op read.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select r from OrderReturn r where r.id = :id")
    Optional<OrderReturn> findByIdForUpdate(@Param("id") UUID id);

    Page<OrderReturn> findByConsumerIdOrderByCreatedAtDesc(UUID consumerId, Pageable pageable);

    Page<OrderReturn> findByOrderIdOrderByCreatedAtDesc(UUID orderId, Pageable pageable);

    Page<OrderReturn> findAllByOrderByCreatedAtDesc(Pageable pageable);

    long countByOrderId(UUID orderId);

    /**
     * CodeRabbit agent findings (2026-10-26T11:43 export), row 1 — the
     * goods-and-tax refund budget's one fixed aggregate: the frozen shares
     * of every return of the order whose share is already frozen and will
     * execute (or already executed) — the SAME counted statuses the
     * quantity-overlap guard reads (REQUESTED through COMPLETED consume
     * units; REQUESTED carries no frozen share yet, so only APPROVED /
     * RECEIVED / COMPLETED sum here). One statement, no per-return walk —
     * the row 6 discipline on this repository.
     */
    @Query("select coalesce(sum(r.refundAmountMinor), 0) from OrderReturn r "
            + "where r.orderId = :orderId and r.status in :statuses")
    long sumFrozenSharesByOrderIdAndStatusIn(@Param("orderId") UUID orderId,
                                             @Param("statuses") List<OrderReturn.ReturnStatus> statuses);

    /**
     * Row 1's drift count: how many frozen shares the budget's rounding
     * allowance must cover (each return rounds its own share — at most half
     * a minor unit up — so k shares drift less than k/2 above the exact
     * total).
     */
    long countByOrderIdAndStatusIn(UUID orderId, List<OrderReturn.ReturnStatus> statuses);

    /**
     * F-002 review (CodeRabbit Major on the expiration sweep): is this order
     * an EXCHANGE's replacement? The link is set once, in the SAME
     * transaction that creates the replacement order (OrderReturnsService
     * .complete saves the order and completes the return atomically), and a
     * COMPLETED return can never be un-completed — so a committed answer is
     * durable truth, never a race window. The sweep's locked cancellation
     * edge consults this so a replacement can never be swept as "unpaid":
     * a replacement is born zero-total with NO payment intent by design
     * (its money never flows — the original order already paid), so the
     * payment gate can only ever answer "not settled" for it.
     */
    boolean existsByReplacementOrderId(UUID replacementOrderId);

    /**
     * The sweep's unlocked pre-filter twin of {@link #existsByReplacementOrderId}:
     * the window's replacement orders in ONE read (no per-candidate N+1) —
     * the batch discipline the row 6 precedent set on this repository.
     */
    List<OrderReturn> findByReplacementOrderIdIn(List<UUID> replacementOrderIds);
}
