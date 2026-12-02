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
     * the machine's own edge — one failure never rolls back the sweep.
     */
    @Scheduled(fixedDelayString = "${marketplace.orders.unpaid-expiry-scan-interval-ms:300000}",
            initialDelayString = "${marketplace.orders.unpaid-expiry-scan-initial-delay-ms:120000}")
    public void expireUnpaidOrders() {
        Instant cutoff = Instant.now().minus(unpaidExpiryTtlMinutes, ChronoUnit.MINUTES);
        List<Order> candidates = orderRepository.findByStatusInAndPlacedAtBefore(OPEN_STATES, cutoff);
        int cancelled = 0;
        for (Order candidate : candidates) {
            if (paymentIntentLookupPort.isOrderPayableSettled(candidate.getId())) {
                // Money landed at least once — the order is in a money flow
                // (paid, refunding, refunded); the sweep never touches it.
                continue;
            }
            try {
                ordersService.cancel(candidate.getId(), EXPIRY_REASON);
                cancelled++;
            } catch (ConflictException ex) {
                // A delivery-linked order refuses the direct edge by design —
                // the delivery lifecycle owns its cancellation. Skip honestly.
                log.info("Unpaid-order expiry skipped order {} — the delivery lifecycle owns it: {}",
                        candidate.getId(), ex.getMessage());
            } catch (ResourceNotFoundException ex) {
                // The order moved on between the read and the cancellation —
                // a fresh sweep reads the committed truth. Skip honestly.
                log.info("Unpaid-order expiry skipped order {} — it moved on: {}",
                        candidate.getId(), ex.getMessage());
            }
        }
        if (!candidates.isEmpty() || cancelled > 0) {
            log.info("Unpaid-order expiry sweep: {} candidate(s) before cutoff, {} cancelled, ttl={}m",
                    candidates.size(), cancelled, unpaidExpiryTtlMinutes);
        }
    }
}
