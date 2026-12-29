package com.marketplace.orders;

import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F-002: the unpaid-order expiration sweep's unit gate — the sweep reads the
 * open-order candidates, settles the payment fact per candidate, cancels
 * only the unpaid ones through the machine's own sweep edge (the locked
 * money re-check inside the edge's own transaction — the CodeRabbit TOCTOU
 * Major), sweeps with a cutoff of now minus the TTL, skips the delivery-linked
 * refusal without dying, and survives an unexpected per-candidate failure
 * to cancel the REST of the cycle (the CodeRabbit Minor).
 *
 * <p>The F-005 review round (CodeRabbit): the EXCHANGE-replacement exclusion
 * (the zero-replacement Major — a replacement is born zero-total with no
 * payment intent by design, so only the return's own lifecycle may end it)
 * and the bounded windowed walk (the unbounded-read Minor — every window is
 * walked, so paid-unfulfilled orders never starve the unpaid behind them).</p>
 */
@ExtendWith(MockitoExtension.class)
class UnpaidOrderExpirationServiceTest {

    private static final List<OrderStatus> OPEN_STATES =
            List.of(OrderStatus.PLACED, OrderStatus.CONFIRMED);

    @Mock
    private OrderRepository orderRepository;

    @Mock
    private OrderReturnRepository orderReturnRepository;

    @Mock
    private OrdersService ordersService;

    @Mock
    private PaymentIntentLookupPort paymentIntentLookupPort;

    private UnpaidOrderExpirationService service;

    @BeforeEach
    void setUp() {
        // Manual construction — the house pattern (OrdersServiceTest): the TTL is a
        // primitive constructor argument that @InjectMocks cannot resolve (it
        // passes null for an unmatched parameter, and unboxing null into a long
        // fails inside the constructor). The collaborators are the four mocks.
        service = new UnpaidOrderExpirationService(
                orderRepository, orderReturnRepository, ordersService, paymentIntentLookupPort, 60);
    }

    @Test
    void cancelsOnlyTheUnpaidCandidatesThroughTheMachineEdge() {
        Order unpaid = openOrder();
        Order paid = openOrder();
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(unpaid, paid));
        when(paymentIntentLookupPort.isOrderPayableSettled(unpaid.getId())).thenReturn(false);
        when(paymentIntentLookupPort.isOrderPayableSettled(paid.getId())).thenReturn(true);

        service.expireUnpaidOrders();

        verify(ordersService).cancelUnpaidForSweep(unpaid.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
        verify(ordersService, never()).cancelUnpaidForSweep(eq(paid.getId()), any(String.class));
    }

    @Test
    void sweepsWithACutoffOfNowMinusTheConfiguredTtl() {
        // A fresh order (placed now) must never be a candidate: the cutoff is
        // exactly now minus the TTL, so only orders older than it are read.
        UnpaidOrderExpirationService thirtyMinutes = new UnpaidOrderExpirationService(
                orderRepository, orderReturnRepository, ordersService, paymentIntentLookupPort, 30);
        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of());

        Instant before = Instant.now();
        thirtyMinutes.expireUnpaidOrders();
        Instant after = Instant.now();

        verify(orderRepository).findSweepWindowAfter(eq(OPEN_STATES), cutoff.capture(),
                any(Instant.class), any(UUID.class), any(Pageable.class));
        assertThat(cutoff.getValue())
                .isAfterOrEqualTo(before.minus(30, ChronoUnit.MINUTES))
                .isBeforeOrEqualTo(after.minus(30, ChronoUnit.MINUTES));
    }

    @Test
    void aDeliveryLinkedRefusalSkipsTheCandidateWithoutFailingTheSweep() {
        Order linked = openOrder();
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(linked));
        when(paymentIntentLookupPort.isOrderPayableSettled(linked.getId())).thenReturn(false);
        when(ordersService.cancelUnpaidForSweep(linked.getId(), UnpaidOrderExpirationService.EXPIRY_REASON))
                .thenThrow(new ConflictException(
                        "An order linked to an active delivery must be cancelled through its delivery lifecycle"));

        // The sweep completes — the delivery lifecycle owns that order, the log
        // records the honest skip, and nothing propagates to the scheduler.
        service.expireUnpaidOrders();

        verify(ordersService).cancelUnpaidForSweep(linked.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
    }

    @Test
    void aPaymentSettlingBetweenTheReadAndTheEdgeIsSkippedWithoutFailingTheSweep() {
        // The CodeRabbit TOCTOU Major, the sweep's own half: the unlocked pre-read
        // answers "unpaid", but the locked re-read INSIDE the edge's transaction
        // answers "settled" (the money landed between the two reads) — the edge
        // refuses 409 BEFORE any write, and the sweep skips the candidate
        // honestly, never cancelling a paid order.
        Order settledMidFlight = openOrder();
        Order stillUnpaid = openOrder();
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(settledMidFlight, stillUnpaid));
        when(paymentIntentLookupPort.isOrderPayableSettled(settledMidFlight.getId())).thenReturn(false);
        when(paymentIntentLookupPort.isOrderPayableSettled(stillUnpaid.getId())).thenReturn(false);
        when(ordersService.cancelUnpaidForSweep(settledMidFlight.getId(), UnpaidOrderExpirationService.EXPIRY_REASON))
                .thenThrow(new ConflictException(
                        "Order " + settledMidFlight.getId()
                                + " cannot be swept by the unpaid-order expiry — its payment settled"));

        service.expireUnpaidOrders();

        // The paid-despite-the-pre-read candidate is skipped (never cancelled),
        // and the next candidate still releases its stock in THIS sweep.
        verify(ordersService, never())
                .cancel(eq(settledMidFlight.getId()), any(String.class));
        verify(ordersService).cancelUnpaidForSweep(stillUnpaid.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
    }

    @Test
    void anUnexpectedFailureOnOneCandidateDoesNotKillTheSweepForTheRest() {
        // The CodeRabbit Minor: an unexpected per-candidate failure (an
        // infrastructure blip, a serialization error) is logged and skipped —
        // the remaining candidates still release their stock in THIS cycle;
        // the next sweep retries the failed one.
        Order failing = openOrder();
        Order healthy = openOrder();
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(failing, healthy));
        when(paymentIntentLookupPort.isOrderPayableSettled(failing.getId())).thenReturn(false);
        when(paymentIntentLookupPort.isOrderPayableSettled(healthy.getId())).thenReturn(false);
        when(ordersService.cancelUnpaidForSweep(failing.getId(), UnpaidOrderExpirationService.EXPIRY_REASON))
                .thenThrow(new IllegalStateException("a mid-sweep infrastructure blip"));

        service.expireUnpaidOrders();

        // The healthy candidate still cancelled after the failing one.
        verify(ordersService).cancelUnpaidForSweep(healthy.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
    }

    @Test
    void anExchangeReplacementOrderIsNeverSweptEvenWithNoPaymentIntent() {
        // The F-005 review's CodeRabbit Major: the EXCHANGE's replacement is
        // born zero-total with NO payment intent (its money never flows — the
        // original order already paid), so the payment gate answers "not
        // settled" for it — but the return's own lifecycle owns it, never the
        // unpaid-order sweep. The unlocked pre-filter reads the window's
        // replacement links in ONE batch and leaves the replacement alone.
        Order unpaid = openOrder();
        Order replacement = openOrder();
        OrderReturn completedExchange = completedExchangeOn(replacement.getId());
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(unpaid, replacement));
        when(orderReturnRepository.findByReplacementOrderIdIn(any()))
                .thenReturn(List.of(completedExchange));
        when(paymentIntentLookupPort.isOrderPayableSettled(unpaid.getId())).thenReturn(false);

        service.expireUnpaidOrders();

        // The regular unpaid order still cancels; the replacement is never even
        // offered to the payment gate (the pre-filter removed it first), never
        // cancelled, its reserved stock stays for the return's fulfillment.
        verify(ordersService).cancelUnpaidForSweep(unpaid.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
        verify(paymentIntentLookupPort, never()).isOrderPayableSettled(replacement.getId());
        verify(ordersService, never()).cancelUnpaidForSweep(eq(replacement.getId()), any(String.class));
    }

    @Test
    void theLockedEdgeRefusalStillHoldsWhenThePreFilterMissedTheReplacement() {
        // Defense in depth (the reviewer's prescription — BOTH the pre-filter
        // AND the locked edge): if the replacement link were somehow not seen
        // by the pre-read, the machine's own locked cancellation edge inside
        // its transaction refuses with the same honest 409 the settled-money
        // refusal uses — the sweep skips it and never dies.
        Order replacement = openOrder();
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(List.of(replacement));
        // The pre-filter sees nothing (an empty batch read) ...
        when(orderReturnRepository.findByReplacementOrderIdIn(any()))
                .thenReturn(List.of());
        when(paymentIntentLookupPort.isOrderPayableSettled(replacement.getId())).thenReturn(false);
        // ... but the locked edge answers the durable truth.
        when(ordersService.cancelUnpaidForSweep(replacement.getId(), UnpaidOrderExpirationService.EXPIRY_REASON))
                .thenThrow(new ConflictException(
                        "Order " + replacement.getId()
                                + " cannot be swept by the unpaid-order expiry — it is an exchange's"
                                + " replacement order (zero-total by design, its lifecycle is the"
                                + " return's own)"));

        service.expireUnpaidOrders();

        // The edge was consulted (the pre-filter's miss did not skip the
        // candidate) and its refusal skipped the replacement honestly.
        verify(ordersService).cancelUnpaidForSweep(replacement.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
    }

    @Test
    void theWalkContinuesPastAFullWindowSoPaidUnfulfilledOrdersNeverStarveTheUnpaid() {
        // The F-005 review's CodeRabbit Minor (the bounded read): the sweep
        // walks EVERY window — a FULL first window of already-paid-but-
        // unfulfilled orders (the reviewer's own starvation scenario: paid
        // orders stay CONFIRMED until fulfillment) never blocks the unpaid
        // order sitting in the SECOND window from being cancelled in THIS
        // sweep. The first window's size equals SWEEP_WINDOW exactly, so the
        // walk must fetch the next window before it stops.
        Order firstPaid = openOrder();
        Order secondWindowUnpaid = openOrder();
        // The FIRST window is exactly SWEEP_WINDOW rows (all paid — the
        // starvation scenario's own premise), then a SHORT second window
        // carrying the unpaid candidate — the walk stops there.
        List<Order> fullWindow = new java.util.ArrayList<>(
                java.util.stream.IntStream.range(0, UnpaidOrderExpirationService.SWEEP_WINDOW - 1)
                        .mapToObj(i -> openOrder())
                        .toList());
        fullWindow.add(firstPaid); // exactly SWEEP_WINDOW rows
        List<Order> shortWindow = List.of(secondWindowUnpaid);
        when(orderRepository.findSweepWindowAfter(eq(OPEN_STATES), any(Instant.class),
                any(Instant.class), any(UUID.class), any(Pageable.class)))
                .thenReturn(fullWindow, shortWindow);
        // Every order in the full first window is paid (settled) — the
        // starvation scenario's own premise.
        when(paymentIntentLookupPort.isOrderPayableSettled(any(UUID.class))).thenReturn(true);
        when(paymentIntentLookupPort.isOrderPayableSettled(secondWindowUnpaid.getId())).thenReturn(false);

        service.expireUnpaidOrders();

        // The unpaid order in the SECOND window still cancelled in THIS sweep.
        verify(ordersService).cancelUnpaidForSweep(secondWindowUnpaid.getId(),
                UnpaidOrderExpirationService.EXPIRY_REASON);
        verify(ordersService, never()).cancelUnpaidForSweep(eq(firstPaid.getId()), any(String.class));
    }

    private Order openOrder() {
        // A fresh PLACED order (the machine's own open state): the sweep's
        // candidate read hands these back; the payment port decides the rest.
        return Order.placed(UUID.randomUUID(), 5000L, "SAR", UUID.randomUUID());
    }

    private OrderReturn completedExchangeOn(UUID replacementOrderId) {
        // A COMPLETED EXCHANGE return whose replacement link is the given
        // order — the durable marker the sweep's exclusion reads (set once,
        // in the same transaction that created the replacement, never
        // un-set).
        OrderReturn r = OrderReturn.requested(UUID.randomUUID(), UUID.randomUUID(),
                OrderReturn.ReturnType.EXCHANGE, "damaged on arrival", "SAR", Instant.now());
        r.approve(0L, Instant.now());
        r.receive(Instant.now());
        r.complete(replacementOrderId, Instant.now());
        return r;
    }
}
