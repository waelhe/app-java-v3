package com.marketplace.orders;

import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import com.marketplace.shared.api.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * F-002 (adversarial review 2026-12-01): the unpaid-order expiration sweep.
 *
 * <p><b>The defect this closes:</b> placement reserves stock atomically, but
 * nothing ever released it when the buyer never paid — an authenticated
 * consumer could loop {@code add-to-cart → place} and pin the whole
 * shelf's {@code reserved_quantity} with unpaid {@code PLACED} orders, and
 * every legitimate buyer then answered 409 on the reservation UPDATE. The
 * machine had no time edge for the unpaid state.</p>
 *
 * <p><b>The mechanism (the house scheduling contract — SYSTEM.md §7, the
 * {@code WebhookInboxRecovery} precedent):</b> a
 * {@code @Scheduled} sweep that runs <em>without</em> a transaction, reads
 * the open-order candidates, settles the payment fact per candidate through
 * {@link PaymentIntentLookupPort#isOrderPayableSettled}, and cancels each
 * unpaid candidate through the machine's OWN guarded edge
 * {@link OrdersService#cancel} — so every invariant (stock release, the
 * delivery-link refusal, the money settlement listener) is the production
 * path's, never a reimplementation. A money-landed order is never swept,
 * whatever its state; a cancellation failure (a delivery-linked order) is
 * logged and skipped, never a trap for the sweep.</p>
 *
 * <p>Scheduling is active app-wide via CacheConfig's
 * {@code @EnableScheduling}. Both knobs are env-tunable with the standard
 * relaxed binding ({@code MARKETPLACE_ORDERS_UNPAID_EXPIRY_TTL_MINUTES},
 * {@code MARKETPLACE_ORDERS_UNPAID_EXPIRY_SCAN_INTERVAL_MS}).</p>
 */
@Component
public class UnpaidOrderExpirationService {

    private static final Logger log = LoggerFactory.getLogger(UnpaidOrderExpirationService.class);

    /** The machine's open states — exactly the states the cancellation edge admits. */
    private static final List<OrderStatus> OPEN_STATES = List.of(
            OrderStatus.PLACED, OrderStatus.CONFIRMED);

    /** The fixed, auditable reason the sweep's cancellations carry. */
    static final String EXPIRY_REASON = "unpaid order expired";

    /**
     * F-002 review (CodeRabbit, the unbounded-sweep-read Minor): the bounded
     * window the sweep reads at a time — the per-window memory stays flat no
     * matter how many open orders the table carries, and the sweep still
     * walks EVERY window (no first-page starvation of the unpaid behind the
     * paid-unfulfilled).
     */
    static final int SWEEP_WINDOW = 250;

    /** The keyset walk's starting cursor: before every real candidate. */
    private static final Instant EPOCH_CURSOR = Instant.EPOCH;
    private static final UUID ZERO_UUID = new UUID(0L, 0L);

    private final OrderRepository orderRepository;
    private final OrderReturnRepository orderReturnRepository;
    private final OrdersService ordersService;
    private final PaymentIntentLookupPort paymentIntentLookupPort;
    private final long unpaidExpiryTtlMinutes;

    public UnpaidOrderExpirationService(
            OrderRepository orderRepository,
            OrderReturnRepository orderReturnRepository,
            OrdersService ordersService,
            PaymentIntentLookupPort paymentIntentLookupPort,
            @Value("${marketplace.orders.unpaid-expiry-ttl-minutes:60}") long unpaidExpiryTtlMinutes) {
        this.orderRepository = orderRepository;
        this.orderReturnRepository = orderReturnRepository;
        this.ordersService = ordersService;
        this.paymentIntentLookupPort = paymentIntentLookupPort;
        this.unpaidExpiryTtlMinutes = unpaidExpiryTtlMinutes;
    }

    /**
     * The sweep: cancel every open order older than the TTL whose payment
     * never landed. Each cancellation runs in its own transaction through
     * the machine's own sweep edge — one failure never rolls back the
     * sweep. The money fact is settled TWICE by design: the unlocked
     * pre-read below is the cheap filter, and the sweep's own cancel edge
     * ({@link OrdersService#cancelUnpaidForSweep}) re-reads it under the
     * intent row's PESSIMISTIC_WRITE lock INSIDE the cancellation
     * transaction — a payment settlement landing between the two reads
     * serializes on that lock, so a paid order is NEVER swept (the
     * CodeRabbit TOCTOU Major). Each candidate is isolated: an unexpected
     * failure on one candidate is logged and skipped — the next candidate
     * still cancels in THIS sweep (the CodeRabbit Minor).
     */
    @Scheduled(fixedDelayString = "${marketplace.orders.unpaid-expiry-scan-interval-ms:300000}",
            initialDelayString = "${marketplace.orders.unpaid-expiry-scan-initial-delay-ms:120000}")
    public void expireUnpaidOrders() {
        Instant cutoff = Instant.now().minus(unpaidExpiryTtlMinutes, ChronoUnit.MINUTES);
        // F-002 review (CodeRabbit, the unbounded-sweep-read Minor): the
        // windowed keyset walk — at most SWEEP_WINDOW candidates in memory
        // at any moment, in the complete stable (placedAt, id) order, and
        // EVERY window is walked (the walk stops only at a short window), so
        // a window of paid-unfulfilled orders cannot starve the unpaid ones
        // behind it. The cursor advances to the window's LAST row whatever
        // happened to it — placedAt never changes and id is unique — so the
        // cancellations inside a window never shift the next window's
        // continuation (the OFFSET-shift the seek pattern exists to avoid).
        int totalCandidates = 0;
        int cancelled = 0;
        Instant cursorPlacedAt = EPOCH_CURSOR;
        UUID cursorId = ZERO_UUID;
        while (true) {
            List<Order> window = orderRepository.findSweepWindowAfter(OPEN_STATES, cutoff,
                    cursorPlacedAt, cursorId, PageRequest.of(0, SWEEP_WINDOW,
                            Sort.by("placedAt").ascending().and(Sort.by("id").ascending())));
            if (window.isEmpty()) {
                break;
            }
            totalCandidates += window.size();
            // F-002 review (the CodeRabbit zero-replacement Major), the
            // unlocked pre-filter: the window's EXCHANGE replacement orders
            // in ONE batch read — they are zero-total with no payment intent
            // BY DESIGN (their money never flows; the original already
            // paid), so the payment gate below can only ever answer "not
            // settled" for them and the machine's own locked edge would
            // otherwise cancel the replacement the return just completed
            // (releasing its reserved stock and stranding the return). The
            // locked refusal inside cancelUnpaidForSweep is the decision of
            // record; this pre-filter only saves the pointless edge call.
            Set<UUID> replacements = new HashSet<>();
            for (OrderReturn r : orderReturnRepository.findByReplacementOrderIdIn(
                    window.stream().map(Order::getId).toList())) {
                replacements.add(r.getReplacementOrderId());
            }
            for (Order candidate : window) {
                if (replacements.contains(candidate.getId())) {
                    log.debug("Unpaid-order expiry leaves order {} — it is an exchange's"
                            + " replacement (zero-total by design)", candidate.getId());
                    continue;
                }
                try {
                    if (paymentIntentLookupPort.isOrderPayableSettled(candidate.getId())) {
                        // Money landed at least once — the order is in a money flow
                        // (paid, refunding, refunded); the sweep never touches it.
                        // An unlocked optimization: the locked re-read inside the
                        // cancel edge below is the decision of record.
                        continue;
                    }
                    ordersService.cancelUnpaidForSweep(candidate.getId(), EXPIRY_REASON);
                    cancelled++;
                } catch (ConflictException ex) {
                    // Either the machine's own guards refused (a delivery-linked
                    // order — the delivery lifecycle owns its cancellation), the
                    // locked money re-read answered the settled truth (the
                    // payment landed between the reads — the sweep leaves the
                    // order alone), or the locked replacement refusal fired (the
                    // pre-filter missed nothing — defense in depth held).
                    // Skip honestly, never a trap for the sweep.
                    log.info("Unpaid-order expiry skipped order {} — {}: {}",
                            candidate.getId(), ex.getClass().getSimpleName(), ex.getMessage());
                } catch (ResourceNotFoundException ex) {
                    // The order moved on between the read and the cancellation —
                    // a fresh sweep reads the committed truth. Skip honestly.
                    log.info("Unpaid-order expiry skipped order {} — it moved on: {}",
                            candidate.getId(), ex.getMessage());
                } catch (RuntimeException ex) {
                    // One candidate's unexpected failure (an infrastructure
                    // blip, a serialization error) must never kill the sweep —
                    // the remaining candidates still release their stock in
                    // THIS cycle; the next sweep retries this one.
                    log.warn("Unpaid-order expiry failed on order {} — skipping to the next candidate",
                            candidate.getId(), ex);
                }
            }
            Order last = window.get(window.size() - 1);
            cursorPlacedAt = last.getPlacedAt();
            cursorId = last.getId();
            if (window.size() < SWEEP_WINDOW) {
                break; // the walk reached the table's tail — nothing follows
            }
        }
        if (totalCandidates > 0 || cancelled > 0) {
            log.info("Unpaid-order expiry sweep: {} candidate(s) before cutoff, {} cancelled, ttl={}m",
                    totalCandidates, cancelled, unpaidExpiryTtlMinutes);
        }
    }
}
