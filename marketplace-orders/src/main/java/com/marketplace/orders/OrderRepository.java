package com.marketplace.orders;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface OrderRepository extends JpaRepository<Order, UUID> {

    /**
     * F-002: the unpaid-order expiration sweep's candidate read — every
     * OPEN order (PLACED or CONFIRMED) placed before the cutoff. The
     * caller settles the payment fact per candidate before cancelling, so
     * a paid order is never swept.
     */
    List<Order> findByStatusInAndPlacedAtBefore(Collection<OrderStatus> statuses, Instant cutoff);

    /**
     * F-002 review (CodeRabbit, the unbounded-sweep-read Minor): the sweep's
     * BOUNDED window read — the open-state candidates older than the cutoff,
     * in the complete stable order ({@code placedAt ASC, id ASC}), at most
     * {@code pageable.getPageSize()} rows. The sweep walks EVERY window (it
     * never stops at the first page), so a window full of paid-unfulfilled
     * orders cannot starve the unpaid ones behind it — the reviewer's own
     * starvation warning — while the per-window memory stays bounded no
     * matter how many open orders the table carries.
     *
     * <p>The keyset seek (the Spring Data JPA keyset/seek pattern): strictly
     * AFTER the cursor row ({@code placedAt, id}). The cursor is stable by
     * construction — {@code placedAt} never changes and {@code id} is unique
     * — so the rows this sweep already cancelled (which drop out of the
     * open statuses) never shift the seek's continuation, unlike an OFFSET
     * page. The FIRST window passes the epoch cursor (every real candidate
     * is placed after the epoch, so the disjunction's first arm carries it),
     * keeping one predicate shape for both windows and avoiding a
     * nullable-cursor JPQL branch. The (placedAt, id) ORDER rides the
     * Pageable's Sort alone — the one source of the keyset order the seek's
     * correctness depends on (the documented dynamic-sort-on-@Query
     * pattern: no static ORDER BY in the query text).</p>
     */
    @Query("select o from Order o where o.status in :statuses and o.placedAt < :cutoff"
            + " and (o.placedAt > :cursorPlacedAt"
            + " or (o.placedAt = :cursorPlacedAt and o.id > :cursorId))")
    List<Order> findSweepWindowAfter(@Param("statuses") Collection<OrderStatus> statuses,
                                     @Param("cutoff") Instant cutoff,
                                     @Param("cursorPlacedAt") Instant cursorPlacedAt,
                                     @Param("cursorId") UUID cursorId,
                                     Pageable pageable);

    /**
     * A-11: the buyer's own order history, newest-first (the D-N5 complete
     * ordering key — {@code placedAt DESC, id DESC} — so pages neither
     * shuffle nor shift).
     */
    Page<Order> findByConsumerIdOrderByPlacedAtDescIdDesc(UUID consumerId, Pageable pageable);

    /**
     * Stage 6 (ADR-0002): the settlement listener's lookup — the payment's
     * COMPLETED event arrives keyed by intent; the machine's link (the
     * V184 column, unique per order) resolves the order.
     */
    Optional<Order> findByPaymentIntentId(UUID paymentIntentId);

    /**
     * The merchant surface (the Saleor study's Phase-1 slice, PR #602):
     * the seller's own sold-order history, newest-first — the buyer's
     * {@code findByConsumerIdOrderByPlacedAtDescIdDesc} twin, the same
     * D-N5 complete ordering key ({@code placedAt DESC, id DESC}) so pages
     * neither shuffle nor shift. ADR-0010: one order carries one seller,
     * so the single-column match is the whole scoping predicate.
     */
    Page<Order> findBySellerIdOrderByPlacedAtDescIdDesc(UUID sellerId, Pageable pageable);
 
    /** Serialized order/delivery handoff; only the order owner mutates this association. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findByIdForUpdate(@Param("id") UUID id);
}
