package com.marketplace.payments;

import static org.junit.jupiter.api.Assertions.assertNull;
import java.time.LocalDate;
import com.marketplace.shared.api.BookingInfo;
import com.marketplace.shared.api.BookingParticipantProvider;
import com.marketplace.shared.api.CacheInvalidationRequested;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentDetails;
import com.marketplace.shared.api.PaymentStateChangedEvent;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.security.CurrentUserProvider;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import jakarta.validation.constraints.Min;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.instancio.Instancio.create;
import static org.instancio.Instancio.of;
import static org.instancio.Select.field;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PaymentsServiceTest {

    private final PaymentIntentRepository intentRepository = mock(PaymentIntentRepository.class);
    private final PaymentRepository paymentRepository = mock(PaymentRepository.class);
    private final PaymentWebhookEventRepository webhookEventRepository = mock(PaymentWebhookEventRepository.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
    private final BookingParticipantProvider bookingParticipantProvider = mock(BookingParticipantProvider.class);
    private final PaymentWebhookSecurity webhookSecurity = mock(PaymentWebhookSecurity.class);
    @SuppressWarnings("unchecked")
    private final ObjectProvider<PspChannel> pspChannel = mock(ObjectProvider.class);
    private final Authentication authentication = mock(Authentication.class);
    private final WebhookEventRecorder webhookEventRecorder = new WebhookEventRecorder(webhookEventRepository);
    private final PaymentIntentSettlementService settlementService = new PaymentIntentSettlementService(
            intentRepository, paymentRepository, eventPublisher, webhookEventRecorder);
    private final SettlementEligibilityService settlementEligibilityService = new SettlementEligibilityService(
            mock(com.marketplace.shared.api.LedgerReadPort.class), intentRepository, bookingParticipantProvider);
    private final PaymentRefundOperationJournal refundOperationJournal =
            mock(PaymentRefundOperationJournal.class);

    private final PaymentsService service = new PaymentsService(
            intentRepository,
            paymentRepository,
            webhookEventRepository,
            eventPublisher,
            currentUserProvider,
            bookingParticipantProvider,
            webhookSecurity,
            webhookEventRecorder,
            settlementService,
            settlementEligibilityService,
            pspChannel,
            new CommissionProperties(java.math.BigDecimal.valueOf(0.10)),
            refundOperationJournal
    );

    @Test
    void createIntent_savesNewIntentUsingBookingPrice() {
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        String idempotencyKey = "key-123";
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();

        when(intentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.empty());
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent intent = service.createIntent(bookingId, consumerId, idempotencyKey);

        assertEquals(PaymentIntentStatus.CREATED, intent.getStatus());
        assertEquals(bookingId, intent.getBookingId());
        assertEquals(5000L, intent.getAmountCents());
        // ADR-0013 (D2): the announced rate froze onto the intent at creation.
        org.assertj.core.api.Assertions.assertThat(intent.getCommissionRate())
                .isEqualByComparingTo("0.10");
    }

    @Test
    void createIntent_freezesTheAnnouncedCommissionRateAtCreation() {
        // ADR-0013 (D2): the freeze is the SERVICE's own read of the
        // announced rate (never caller-supplied) — a service constructed
        // with a non-default rate freezes THAT rate onto every intent it
        // creates; the ledger will post the frozen value, never the live
        // configuration (the listener's own tests prove the posting side).
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();
        PaymentsService quarterRate = new PaymentsService(
                intentRepository,
                paymentRepository,
                webhookEventRepository,
                eventPublisher,
                currentUserProvider,
                bookingParticipantProvider,
                webhookSecurity,
                webhookEventRecorder,
                settlementService,
                settlementEligibilityService,
                pspChannel,
                new CommissionProperties(java.math.BigDecimal.valueOf(0.25)),
                refundOperationJournal);

        when(intentRepository.findByIdempotencyKey(null)).thenReturn(Optional.empty());
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent intent = quarterRate.createIntent(bookingId, consumerId, null);

        org.assertj.core.api.Assertions.assertThat(intent.getCommissionRate())
                .as("the frozen rate is the announced one at creation, never caller-supplied")
                .isEqualByComparingTo("0.25");
    }

    @Test
    void createIntent_carriesBookingCurrency_roadmapB4() {
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "USD")
                .create();

        when(intentRepository.findByIdempotencyKey(null)).thenReturn(Optional.empty());
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent intent = service.createIntent(bookingId, consumerId, null);

        assertEquals("USD", intent.getCurrency());
    }

    @Test
    void createIntent_idempotencyReturnsExisting() {
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        String idempotencyKey = "key-123";
        PaymentIntent existing = of(PaymentIntent.class)
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getConsumerId), consumerId)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .set(field(PaymentIntent::getIdempotencyKey), idempotencyKey)
                .create();

        when(intentRepository.findByIdempotencyKey(idempotencyKey)).thenReturn(Optional.of(existing));

        PaymentIntent result = service.createIntent(bookingId, consumerId, idempotencyKey);

        assertEquals(existing.getId(), result.getId());
        verify(intentRepository, never()).save(any());
        verifyNoInteractions(bookingParticipantProvider);
    }

    @Test
    void createIntent_rejectsWhenUserIsNotBookingParticipant() {
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);

        assertThrows(AccessDeniedException.class, () -> service.createIntent(bookingId, consumerId, null));
    }

    @Test
    void createIntent_rejectsWhenBookingNotConfirmed() {
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "PENDING")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);

        assertThrows(IllegalStateException.class, () -> service.createIntent(bookingId, consumerId, null));
    }

    // ---- R4 (comprehensive-review-ar-fix plan §4/R4): one collectible attempt per booking ----

    @Test
    void createIntent_rejectsWhileACollectibleAttemptIsLive() {
        // The defect's own shape: a second intent for the same booking —
        // the optional idempotency key never prevented it. The guard
        // answers the friendly Conflict; V74's partial unique index is the
        // concurrency backstop behind it.
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        PaymentIntent liveAttempt = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), create(UUID.class))
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.CREATED)
                .create();
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.findFirstByBookingIdAndStatusNotInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.RETRYABLE)).thenReturn(Optional.of(liveAttempt));

        assertThrows(com.marketplace.shared.api.ConflictException.class,
                () -> service.createIntent(bookingId, consumerId, null));
        verify(intentRepository, never()).save(any(PaymentIntent.class));
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    void createIntent_rejectsAfterTheBookingCollected() {
        // The double-charge window: the booking is PAID (a collected row
        // exists) — a fresh attempt would charge it again. The plan's model
        // sentence: a new intent only after the previous FAILED or was
        // CANCELLED, so SUCCEEDED (and PARTIALLY_REFUNDED / REFUNDED) block
        // the creation too.
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        PaymentIntent paidIntent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), create(UUID.class))
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .create();
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "SAR")
                .create();
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.findFirstByBookingIdAndStatusNotInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.RETRYABLE)).thenReturn(Optional.of(paidIntent));

        assertThrows(com.marketplace.shared.api.ConflictException.class,
                () -> service.createIntent(bookingId, consumerId, null));
        verify(intentRepository, never()).save(any(PaymentIntent.class));
    }

    @Test
    void createIntent_allowsANewAttemptAfterThePreviousFailed() {
        // The model's own allowance: FAILED (and CANCELLED) are retryable —
        // the blocking search finds nothing, the attempt is created.
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        BookingInfo bookingInfo = of(BookingInfo.class)
                .set(field(BookingInfo::consumerId), consumerId)
                .set(field(BookingInfo::status), "CONFIRMED")
                .set(field(BookingInfo::priceCents), 5000L)
                .set(field(BookingInfo::currency), "USD")
                .create();
        when(bookingParticipantProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo);
        when(intentRepository.findFirstByBookingIdAndStatusNotInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.RETRYABLE)).thenReturn(Optional.empty());
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent intent = service.createIntent(bookingId, consumerId, null);

        assertEquals(PaymentIntentStatus.CREATED, intent.getStatus());
        verify(intentRepository).save(any(PaymentIntent.class));
    }

    @Test
    void processIntent_propagatesCircuitBreakerOpenWithoutFallback() {
        UUID id = create(UUID.class);
        CallNotPermittedException circuitOpen = CallNotPermittedException.createCallNotPermittedException(
                io.github.resilience4j.circuitbreaker.CircuitBreaker.ofDefaults("paymentProcessing")
        );
        when(intentRepository.findById(id)).thenThrow(circuitOpen);

        assertThrows(CallNotPermittedException.class, () -> service.processIntent(id, authentication));
    }

    @Test
    void cancelIntent_succeedsForCreatedIntent() {
        UUID id = create(UUID.class);
        UUID consumerId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getConsumerId), consumerId)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.CREATED)
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);

        PaymentIntent cancelled = service.cancelIntent(id, authentication);

        assertEquals(PaymentIntentStatus.CANCELLED, cancelled.getStatus());
    }

    @Test
    void getIntent_throwsWhenNotFound() {
        UUID id = create(UUID.class);
        when(intentRepository.findById(id)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.getIntent(id));
    }

    @Test
    void getIntent_returnsIntent() {
        UUID id = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), id)
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));

        PaymentIntent result = service.getIntent(id);

        assertEquals(id, result.getId());
    }

    @Test
    void getIntentForUser_allowsConsumer() {
        UUID id = create(UUID.class);
        UUID consumerId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), id)
                .set(field(PaymentIntent::getConsumerId), consumerId)
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);

        PaymentIntent result = service.getIntentForUser(id, authentication);

        assertEquals(id, result.getId());
    }

    @Test
    void getIntentForUser_rejectsNonParticipant() {
        UUID id = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), id)
                .set(field(PaymentIntent::getConsumerId), create(UUID.class))
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(create(UUID.class));

        assertThrows(AccessDeniedException.class, () -> service.getIntentForUser(id, authentication));
    }

    @Test
    void getIntentForUser_allowsAdmin() {
        UUID id = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), id)
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);

        PaymentIntent result = service.getIntentForUser(id, authentication);

        assertEquals(id, result.getId());
    }

    @Test
    void confirmIntent_marksSucceededAndPublishesEvent() {
        UUID id = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), id)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PROCESSING)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .create();
        when(intentRepository.findById(id)).thenReturn(Optional.of(intent));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent result = service.confirmIntent(id, "ext-1");

        assertEquals(PaymentIntentStatus.SUCCEEDED, result.getStatus());
        verify(eventPublisher).publishEvent(any(PaymentStateChangedEvent.class));
    }

    @Test
    void refundPayment_marksRefunded() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 5000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 0L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId).payment();

        assertEquals(PaymentStatus.REFUNDED, result.getStatus());
        assertEquals(result.getAmountCents(), result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_withAmount_partialRefund() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 0L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId, 3000L).payment();

        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(3000L, result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_withNullAmount_fullRefund() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 0L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId, null).payment();

        assertEquals(PaymentStatus.REFUNDED, result.getStatus());
        assertEquals(10000L, result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_withExactAmount_fullRefund() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 5000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 0L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId, 5000L).payment();

        assertEquals(PaymentStatus.REFUNDED, result.getStatus());
        assertEquals(5000L, result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_multiplePartials_accumulates() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 3000L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PARTIALLY_REFUNDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 3000L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId, 2000L).payment();

        assertEquals(PaymentStatus.PARTIALLY_REFUNDED, result.getStatus());
        assertEquals(5000L, result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_accumulationToFull_refunds() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 8000L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PARTIALLY_REFUNDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 8000L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        Payment result = service.refundPayment(paymentId, 2000L).payment();

        assertEquals(PaymentStatus.REFUNDED, result.getStatus());
        assertEquals(10000L, result.getRefundedAmountCents());
    }

    @Test
    void refundPayment_hasMinAnnotationOnAmountCents() throws Exception {
        var method = PaymentsService.class.getMethod("refundPayment", UUID.class, Long.class);
        var annotation = method.getParameters()[1].getAnnotation(Min.class);
        assertNotNull(annotation, "@Min annotation required on amountCents parameter");
        assertEquals(1, annotation.value());
    }

    @Test
    void refundPayment_overflow_throwsConflictException() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 8000L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PARTIALLY_REFUNDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 8000L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));

        assertThrows(ConflictException.class, () -> service.refundPayment(paymentId, 5000L));
    }

    @Test
    void refundPayment_intentOverflow_throwsConflictException() {
        UUID paymentId = create(UUID.class);
        UUID intentId = create(UUID.class);
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), paymentId)
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 10000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        payment.markCompleted("ext-1");
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PARTIALLY_REFUNDED)
                .set(field(PaymentIntent::getAmountCents), 10000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 9000L)
                .create();
        when(paymentRepository.findById(paymentId)).thenReturn(Optional.of(payment));
        when(intentRepository.findByIdForUpdate(intentId)).thenReturn(Optional.of(intent));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThrows(ConflictException.class, () -> service.refundPayment(paymentId, 2000L));
    }

    @Test
    void webhookEvent_processesSuccessfully() {
        String eventId = "evt_new";
        when(webhookEventRepository.findByProviderAndEventId("stripe", eventId)).thenReturn(Optional.empty());
        when(webhookEventRepository.save(any(PaymentWebhookEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean created = service.processWebhookEvent("stripe", eventId, "payment_intent.succeeded", "sig");

        assertTrue(created);
        verify(webhookSecurity).validateSignature("stripe", eventId, "payment_intent.succeeded", null, null, "sig");
    }

    @Test
    void webhookEvent_succeededDispatchesConfirmIntent() {
        String eventId = "evt_dispatch";
        UUID intentId = create(UUID.class);
        String externalId = "pi_test_123";
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PROCESSING)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .create();

        when(webhookEventRepository.findByProviderAndEventId("stripe", eventId)).thenReturn(Optional.empty());
        when(webhookEventRepository.save(any(PaymentWebhookEvent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(intentRepository.findById(intentId)).thenReturn(Optional.of(intent));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean created = service.processWebhookEvent("stripe", eventId, "payment_intent.succeeded", "sig", intentId, externalId);

        assertTrue(created);
        verify(intentRepository).findById(intentId);
        verify(eventPublisher).publishEvent(any(PaymentStateChangedEvent.class));
    }

    @Test
    void webhookEvent_succeededWithoutIntentIdLogsWarning() {
        String eventId = "evt_no_intent";
        when(webhookEventRepository.findByProviderAndEventId("stripe", eventId)).thenReturn(Optional.empty());
        when(webhookEventRepository.save(any(PaymentWebhookEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean created = service.processWebhookEvent("stripe", eventId, "payment_intent.succeeded", "sig");

        assertTrue(created);
        verifyNoInteractions(intentRepository);
    }

    @Test
    void webhookEvent_passesNullSignatureToValidator() {
        String eventId = "evt_no_sig";
        when(webhookEventRepository.findByProviderAndEventId("stripe", eventId)).thenReturn(Optional.empty());
        when(webhookEventRepository.save(any(PaymentWebhookEvent.class))).thenAnswer(inv -> inv.getArgument(0));

        boolean created = service.processWebhookEvent("stripe", eventId, "payment.succeeded", null);

        assertTrue(created);
        verify(webhookSecurity).validateSignature("stripe", eventId, "payment.succeeded", null, null, null);
    }

    // ---- S12: autoRefundByBooking state guard (booking cancellation's money half) ----

    @Test
    void autoRefundByBooking_succeededIntent_refundsFully() {
        UUID bookingId = create(UUID.class);
        UUID intentId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.SUCCEEDED)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .create();
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), create(UUID.class))
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.COMPLETED)
                .set(field(Payment::getAmountCents), 5000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        service.autoRefundByBooking(bookingId);

        assertEquals(PaymentIntentStatus.REFUNDED, intent.getStatus());
        assertEquals(5000L, intent.getRefundedAmountCents());
        assertEquals(PaymentStatus.REFUNDED, payment.getStatus());
        assertEquals(5000L, payment.getRefundedAmountCents());
        verify(eventPublisher).publishEvent(new PaymentStateChangedEvent(intentId, "REFUNDED"));
        verify(eventPublisher).publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intentId));
    }

    @Test
    void autoRefundByBooking_partiallyRefundedIntent_completesFullRefund() {
        UUID bookingId = create(UUID.class);
        UUID intentId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PARTIALLY_REFUNDED)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .set(field(PaymentIntent::getRefundedAmountCents), 2000L)
                .create();
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), create(UUID.class))
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PARTIALLY_REFUNDED)
                .set(field(Payment::getAmountCents), 5000L)
                .set(field(Payment::getRefundedAmountCents), 2000L)
                .create();
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));
        when(paymentRepository.save(any(Payment.class))).thenAnswer(inv -> inv.getArgument(0));

        service.autoRefundByBooking(bookingId);

        assertEquals(PaymentIntentStatus.REFUNDED, intent.getStatus());
        assertEquals(5000L, intent.getRefundedAmountCents());
        assertEquals(PaymentStatus.REFUNDED, payment.getStatus());
        verify(eventPublisher).publishEvent(new PaymentStateChangedEvent(intentId, "REFUNDED"));
    }

    @Test
    void autoRefundByBooking_createdIntent_cancelsWithoutCharge() {
        UUID bookingId = create(UUID.class);
        UUID intentId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.CREATED)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .create();
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTIBLE)).thenReturn(Optional.of(intent));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        service.autoRefundByBooking(bookingId);

        assertEquals(PaymentIntentStatus.CANCELLED, intent.getStatus());
        verify(eventPublisher).publishEvent(new PaymentStateChangedEvent(intentId, "CANCELLED"));
        verify(eventPublisher).publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intentId));
        // No charge ever existed — the payment row must not be touched.
        verifyNoInteractions(paymentRepository);
    }

    @Test
    void autoRefundByBooking_processingIntent_recordsTheAbandonment() {
        // Row 15 (agent findings 2026-10-26T11:43 export): the in-flight
        // abandonment is NOT a terminal failure — the remote capture may
        // still win the race. The intent lands CANCELLATION_PENDING, the
        // payment row keeps PENDING (the remote outcome owns its terminal
        // state), and the provider's own events resolve the race (succeeded
        // settles + pays the abandonment refund; failed/canceled/expired
        // resolve to FAILED).
        UUID bookingId = create(UUID.class);
        UUID intentId = create(UUID.class);
        PaymentIntent intent = of(PaymentIntent.class)
                .set(field(PaymentIntent::getId), intentId)
                .set(field(PaymentIntent::getBookingId), bookingId)
                .set(field(PaymentIntent::getStatus), PaymentIntentStatus.PROCESSING)
                .set(field(PaymentIntent::getAmountCents), 5000L)
                .create();
        Payment payment = of(Payment.class)
                .set(field(Payment::getId), create(UUID.class))
                .set(field(Payment::getPaymentIntentId), intentId)
                .set(field(Payment::getStatus), PaymentStatus.PENDING)
                .set(field(Payment::getAmountCents), 5000L)
                .set(field(Payment::getRefundedAmountCents), 0L)
                .create();
        when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                bookingId, PaymentIntentStatus.COLLECTIBLE)).thenReturn(Optional.of(intent));
        when(paymentRepository.findByPaymentIntentId(intentId)).thenReturn(Optional.of(payment));
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        service.autoRefundByBooking(bookingId);

        assertEquals(PaymentIntentStatus.CANCELLATION_PENDING, intent.getStatus());
        // the payment row keeps PENDING — never terminally failed while the
        // remote race is open (the pre-fix pair-FAILED stranded a winning
        // capture with no settlement and no refund)
        assertEquals(PaymentStatus.PENDING, payment.getStatus());
        verify(eventPublisher).publishEvent(new PaymentStateChangedEvent(intentId, "CANCELLATION_PENDING"));
        verify(eventPublisher).publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intentId));
    }

    @Test
    void autoRefundByBooking_terminalStates_areIdempotentNoOps() {
        for (PaymentIntentStatus terminal : new PaymentIntentStatus[]{
                PaymentIntentStatus.REFUNDED, PaymentIntentStatus.FAILED, PaymentIntentStatus.CANCELLED}) {
            UUID bookingId = create(UUID.class);
            UUID intentId = create(UUID.class);
            PaymentIntent intent = of(PaymentIntent.class)
                    .set(field(PaymentIntent::getId), intentId)
                    .set(field(PaymentIntent::getBookingId), bookingId)
                    .set(field(PaymentIntent::getStatus), terminal)
                    .set(field(PaymentIntent::getAmountCents), 5000L)
                    .create();
            // R4: REFUNDED resolves through the COLLECTED search (the switch's
            // no-op case); FAILED and CANCELLED resolve through NEITHER scoped
            // search — both complete as no-ops with nothing stubbed.
            if (terminal == PaymentIntentStatus.REFUNDED) {
                when(intentRepository.findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                        bookingId, PaymentIntentStatus.COLLECTED)).thenReturn(Optional.of(intent));
            }

            // Pre-fix behavior: unconditional markRefunded() threw ConflictException on every
            // resubmission — the eternal Modulith retry loop (S12). The guard completes instead.
            assertDoesNotThrow(() -> service.autoRefundByBooking(bookingId),
                    "terminal state " + terminal + " must complete as no-op");

            assertEquals(terminal, intent.getStatus());
            verify(intentRepository, never()).save(any(PaymentIntent.class));
            verifyNoInteractions(paymentRepository);
            verify(eventPublisher, never()).publishEvent(any(PaymentStateChangedEvent.class));
            verify(eventPublisher, never()).publishEvent(any(CacheInvalidationRequested.class));
        }
    }

    @Test
    void autoRefundByBooking_withoutIntent_completesQuietly() {
        UUID bookingId = create(UUID.class);
        // R4: neither scoped search finds an attempt for the booking.

        assertDoesNotThrow(() -> service.autoRefundByBooking(bookingId));

        verifyNoInteractions(paymentRepository);
        verify(eventPublisher, never()).publishEvent(any());
    }
    // ---- W5 (yelp-level plan §5 — G24): the ad bill's intent ----

    @Test
    void createAdIntent_savesAnAdOriginIntentAndPublishesInitiated() {
        UUID providerId = create(UUID.class);
        UUID campaignId = create(UUID.class);
        String key = "ad-debit-" + campaignId + "-2026-10-01";
        when(intentRepository.findByIdempotencyKey(key)).thenReturn(Optional.empty());
        when(intentRepository.save(any(PaymentIntent.class))).thenAnswer(inv -> inv.getArgument(0));

        PaymentIntent result = service.createAdIntent(providerId, campaignId,
                LocalDate.parse("2026-10-01"), 7500L, "SAR", key);

        assertEquals(PaymentIntentDetails.ORIGIN_AD, result.getOrigin());
        assertEquals(campaignId, result.getAdCampaignId());
        assertNull(result.getBookingId());
        assertEquals(providerId, result.getConsumerId());
        assertEquals(7500L, result.getAmountCents());
        assertEquals("SAR", result.getCurrency());
        assertEquals(PaymentIntentStatus.CREATED, result.getStatus());
        verify(eventPublisher).publishEvent(new PaymentStateChangedEvent(result.getId(), "INITIATED"));
    }

    @Test
    void createAdIntent_idempotentReplayReturnsTheExistingIntent() {
        UUID providerId = create(UUID.class);
        UUID campaignId = create(UUID.class);
        String key = "ad-debit-" + campaignId + "-2026-10-01";
        // Row 39 (agent findings 2026-10-26T13:11): the replay answers only
        // the window's OWN payable — the existing intent carries the same
        // binding tuple (origin, campaign, amount, currency) the listener
        // derives from the frozen window.
        PaymentIntent existing = PaymentIntent.createForAds(providerId, campaignId,
                7500L, "SAR", key, null);
        when(intentRepository.findByIdempotencyKey(key)).thenReturn(Optional.of(existing));

        PaymentIntent result = service.createAdIntent(providerId, campaignId,
                LocalDate.parse("2026-10-01"), 7500L, "SAR", key);

        assertEquals(existing.getId(), result.getId());
        verify(intentRepository, never()).save(any());
    }

    @Test
    void createAdIntent_rejectsAnotherPayersKey() {
        UUID providerId = create(UUID.class);
        UUID campaignId = create(UUID.class);
        String key = "ad-debit-" + campaignId + "-2026-10-01";
        PaymentIntent existing = of(PaymentIntent.class)
                .set(field(PaymentIntent::getConsumerId), UUID.randomUUID())
                .set(field(PaymentIntent::getIdempotencyKey), key)
                .create();
        when(intentRepository.findByIdempotencyKey(key)).thenReturn(Optional.of(existing));

        assertThrows(AccessDeniedException.class, () -> service.createAdIntent(providerId, campaignId,
                LocalDate.parse("2026-10-01"), 7500L, "SAR", key));
    }

    @Test
    void createAdIntent_rejectsANonPositiveAmount() {
        assertThrows(ConflictException.class, () -> service.createAdIntent(
                UUID.randomUUID(), UUID.randomUUID(), LocalDate.parse("2026-10-01"), 0L, "SAR", "k"));
    }

    @Test
    void createIntent_refusesTheReservedServerPayableKeyPrefixes() {
        // CodeRabbit agent findings, rows 17/18: the booking surface lets
        // the CALLER choose the idempotency key, while the order, loan,
        // delivery, and ad-bill paths DERIVE theirs from the payable's
        // identity. A caller key that pre-occupies a derived namespace
        // could make a cheaper booking intent satisfy that payable's gate,
        // so the reserved prefixes are refused outright — the structural
        // isolation layer (the complete origin+payable verification on the
        // reuse paths is the defense in depth).
        UUID bookingId = create(UUID.class);
        UUID consumerId = create(UUID.class);
        for (String reserved : new String[]{
                "order-" + UUID.randomUUID(),
                "loan-" + UUID.randomUUID(),
                "delivery-" + UUID.randomUUID(),
                "ad-debit-" + UUID.randomUUID() + "-2026-10-25"}) {
            assertThrows(com.marketplace.shared.api.ConflictException.class,
                    () -> service.createIntent(bookingId, consumerId, reserved),
                    "the reserved server key prefix must be refused: " + reserved);
        }
        // Nothing was written and no booking info was even consulted — the
        // refusal precedes every read and write of the booking path.
        verifyNoInteractions(bookingParticipantProvider);
        verify(intentRepository, never()).save(any(PaymentIntent.class));
    }
}
