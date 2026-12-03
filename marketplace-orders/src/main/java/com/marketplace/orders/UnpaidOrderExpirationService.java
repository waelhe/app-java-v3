package com.marketplace.orders;

import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import com.marketplace.shared.api.ResourceNotFoundException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;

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

    private final OrderRepository orderRepository;
    private final OrdersService ordersService;
    private final PaymentIntentLookupPort paymentIntentLookupPort;
    private final long unpaidExpiryTtlMinutes;

    public UnpaidOrderExpirationService(
            OrderRepository orderRepository,
            OrdersService ordersService,
            PaymentIntentLookupPort paymentIntentLookupPort,
            @Value("${marketplace.orders.unpaid-expiry-ttl-minutes:60}") long unpaidExpiryTtlMinutes) {
        this.orderRepository = orderRepository;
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
        List<Order> candidates = orderRepository.findByStatusInAndPlacedAtBefore(OPEN_STATES, cutoff);
        int cancelled = 0;
        for (Order candidate : candidates) {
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
                // order — the delivery lifecycle owns its cancellation) or
                // the locked money re-read answered the settled truth (the
                // payment landed between the reads — the sweep leaves the
                // order alone). Skip honestly, never a trap for the sweep.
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
        if (!candidates.isEmpty() || cancelled > 0) {
            log.info("Unpaid-order expiry sweep: {} candidate(s) before cutoff, {} cancelled, ttl={}m",
                    candidates.size(), cancelled, unpaidExpiryTtlMinutes);
        }
    }
}
