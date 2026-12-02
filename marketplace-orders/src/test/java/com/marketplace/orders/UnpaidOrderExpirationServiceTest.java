package com.marketplace.orders;

import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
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
 */
@ExtendWith(MockitoExtension.class)
class UnpaidOrderExpirationServiceTest {

    private static final List<OrderStatus> OPEN_STATES =
            List.of(OrderStatus.PLACED, OrderStatus.CONFIRMED);

    @Mock
    private OrderRepository orderRepository;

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
        // fails inside the constructor). The collaborators are the three mocks.
        service = new UnpaidOrderExpirationService(
                orderRepository, ordersService, paymentIntentLookupPort, 60);
    }

    @Test
    void cancelsOnlyTheUnpaidCandidatesThroughTheMachineEdge() {
        Order unpaid = openOrder();
        Order paid = openOrder();
        when(orderRepository.findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), any(Instant.class)))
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
                orderRepository, ordersService, paymentIntentLookupPort, 30);
        ArgumentCaptor<Instant> cutoff = ArgumentCaptor.forClass(Instant.class);
        when(orderRepository.findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), any(Instant.class)))
                .thenReturn(List.of());

        Instant before = Instant.now();
        thirtyMinutes.expireUnpaidOrders();
        Instant after = Instant.now();

        verify(orderRepository).findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), cutoff.capture());
        assertThat(cutoff.getValue())
                .isAfterOrEqualTo(before.minus(30, ChronoUnit.MINUTES))
                .isBeforeOrEqualTo(after.minus(30, ChronoUnit.MINUTES));
    }

    @Test
    void aDeliveryLinkedRefusalSkipsTheCandidateWithoutFailingTheSweep() {
        Order linked = openOrder();
        when(orderRepository.findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), any(Instant.class)))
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
        when(orderRepository.findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), any(Instant.class)))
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
        when(orderRepository.findByStatusInAndPlacedAtBefore(eq(OPEN_STATES), any(Instant.class)))
                .thenReturn(List.of(failing, healthy));
        when(paymentIntentLookupPort.isOrderPayableSettled(failing.getId())).thenReturn(false);
        when(paymentIntentLookupPort.isOrderPayableSettled(healthy.getId())).thenReturn(false);
        when(ordersService.cancelUnpaidForSweep(failing.getId(), UnpaidOrderExpirationService.EXPIRY_REASON))
                .thenThrow(new IllegalStateException("a mid-sweep infrastructure blip"));

        service.expireUnpaidOrders();

        // The healthy candidate still cancelled after the failing one.
        verify(ordersService).cancelUnpaidForSweep(healthy.getId(), UnpaidOrderExpirationService.EXPIRY_REASON);
    }

    private Order openOrder() {
        // A fresh PLACED order (the machine's own open state): the sweep's
        // candidate read hands these back; the payment port decides the rest.
        return Order.placed(UUID.randomUUID(), 5000L, "SAR", UUID.randomUUID());
    }
}
