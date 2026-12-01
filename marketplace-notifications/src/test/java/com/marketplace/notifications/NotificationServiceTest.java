package com.marketplace.notifications;

import com.marketplace.shared.api.BookingInfo;
import com.marketplace.shared.api.BookingParticipantProvider;
import com.marketplace.shared.api.PaymentIntentDetails;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import com.marketplace.shared.api.UserLookupPort;
import com.marketplace.shared.api.UserSummary;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.simp.SimpMessagingTemplate;
import org.springframework.security.core.Authentication;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.instancio.Instancio.create;
import static org.instancio.Instancio.of;
import static org.instancio.Select.field;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyMap;
import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class NotificationServiceTest {

    private static final UUID CONSUMER_ID = UUID.randomUUID();
    private static final UUID PROVIDER_ID = UUID.randomUUID();
    private static final String CONSUMER_EMAIL = "consumer@test.com";
    private static final String PROVIDER_EMAIL = "provider@test.com";

    private NotificationService createService(NotificationRepository repository,
                                              BookingParticipantProvider bookingProvider,
                                              PaymentIntentLookupPort paymentIntentLookupPort,
                                              CurrentUserProvider currentUserProvider,
                                              UserLookupPort userLookupPort,
                                              Optional<SimpMessagingTemplate> messagingTemplate,
                                              Optional<com.marketplace.shared.email.EmailSender> emailService) {
        return createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, messagingTemplate, emailService,
                defaultPreferences());
    }

    private NotificationService createService(NotificationRepository repository,
                                              BookingParticipantProvider bookingProvider,
                                              PaymentIntentLookupPort paymentIntentLookupPort,
                                              CurrentUserProvider currentUserProvider,
                                              UserLookupPort userLookupPort,
                                              Optional<SimpMessagingTemplate> messagingTemplate,
                                              Optional<com.marketplace.shared.email.EmailSender> emailService,
                                              NotificationPreferenceService preferences) {
        EmailNotificationService emailNotificationService = new EmailNotificationService(emailService, userLookupPort);
        // B-11: the REAL text source — the production bundles resolve on
        // this module's own classpath, so the delivery tests pin the
        // platform-locale (Arabic) composition exactly as production
        // composes it (the locale pair itself is proven in
        // NotificationTextSourceTest).
        return new NotificationService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, emailNotificationService, messagingTemplate, preferences,
                new NotificationTextSource(),
                new PushTokenService(mock(PushTokenRepository.class),
                        mock(com.marketplace.notifications.push.PushNotificationPort.class),
                        currentUserProvider),
                new DisputeDeliveryWriter(repository),
                new DisputeChannelDelivery(preferences, emailNotificationService, messagingTemplate,
                        org.mockito.Mockito.mock(
                                com.marketplace.notifications.routing.NotificationDeliveryLedger.class),
                        new NotificationTextSource()));
    }

    /**
     * L22 default gate: no override anywhere — every channel enabled. With
     * this the pre-L22 tests keep meaning "the default is exactly the old
     * behavior" (roadmap acceptance criterion 2).
     */
    private NotificationPreferenceService defaultPreferences() {
        NotificationPreferenceService preferences = mock(NotificationPreferenceService.class);
        when(preferences.isChannelEffectivelyEnabled(any(), any(), any())).thenReturn(true);
        return preferences;
    }

    private UserLookupPort mockUserLookup() {
        UserLookupPort lookup = mock(UserLookupPort.class);
        when(lookup.findById(any())).thenReturn(Optional.empty());
        when(lookup.findById(CONSUMER_ID)).thenReturn(Optional.of(
                new UserSummary(CONSUMER_ID, CONSUMER_EMAIL, "Consumer", "CONSUMER", Instant.now(), Instant.now(), null)));
        when(lookup.findById(PROVIDER_ID)).thenReturn(Optional.of(
                new UserSummary(PROVIDER_ID, PROVIDER_EMAIL, "Provider", "PROVIDER", Instant.now(), Instant.now(), null)));
        return lookup;
    }

    private BookingInfo bookingInfo() {
        return new BookingInfo(PROVIDER_ID, CONSUMER_ID, "CONFIRMED", 5000L, "SAR", Instant.now(), Instant.now());
    }

    @Test
    void onBookingCreatedCreatesTwoNotifications() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingCreated(bookingId);

        verify(repository, times(2)).save(any(Notification.class));
    }

    /**
     * B-11 (compliance plan B.6): the delivery journey composes at the
     * platform locale — the in-app row, the email subject/body, and the WS
     * payload all carry the ARABIC rendering of the same fact, with the
     * booking id riding the MessageFormat argument (the machine facts
     * unchanged: type enum, template name, topic destination).
     */
    @Test
    void onBookingCreatedComposesAtThePlatformLocale() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingCreated(bookingId);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(2)).save(saved.capture());
        assertThat(saved.getAllValues().get(0).getMessage())
                .isEqualTo("تم إنشاء الحجز: " + bookingId);
        assertThat(saved.getAllValues().get(1).getMessage())
                .isEqualTo("طلب حجز جديد: " + bookingId);
        verify(emailService).send(eq(CONSUMER_EMAIL), eq("تم إنشاء الحجز"),
                eq("email/notification"), eq(java.util.Map.of("message", "تم إنشاء حجزك " + bookingId + ".")), any());
        verify(emailService).send(eq(PROVIDER_EMAIL), eq("طلب حجز جديد"),
                eq("email/notification"), eq(java.util.Map.of("message", "طلب حجز جديد " + bookingId + " لخدمتك.")), any());
    }

    @Test
    void onBookingCreatedSendsEmailAndWebSocket() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingCreated(bookingId);

        verify(emailService, times(2)).send(anyString(), anyString(), anyString(), anyMap(), any());
        verify(messagingTemplate, times(2)).convertAndSend(anyString(), any(WebSocketNotification.class));
    }

    @Test
    void onBookingConfirmedCreatesOneConsumerNotification_a03() {
        // A-03 (compliance plan 0.6 — the dead BookingConfirmedEvent's
        // delivery): the recipient is the CONSUMER alone — the in-app row
        // lands exactly once, for the party whose booking moved to
        // CONFIRMED. The provider's knowledge of the same moment already
        // rides its own channel (their own confirm action, or the
        // PAYMENT_STATE notification on the autoConfirm path).
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingConfirmed(bookingId);

        verify(repository, times(1)).save(any(Notification.class));
        verify(bookingProvider).getBookingInfo(bookingId);
    }

    @Test
    void onBookingConfirmedSendsConsumerEmailAndWebSocket_a03() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingConfirmed(bookingId);

        // One email and one WS push, both addressed to the consumer alone.
        verify(emailService, times(1)).send(eq(CONSUMER_EMAIL), eq("Booking Confirmed"), anyString(), anyMap(), any());
        verify(emailService, never()).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
        verify(messagingTemplate, times(1))
                .convertAndSend(eq("/topic/notifications/" + CONSUMER_ID), any(WebSocketNotification.class));
    }

    @Test
    void onBookingConfirmedSuppressesEmailForUnsubscribedConsumer_a03() {
        // L22 rides from day one (no new mechanism): the consumer opted out
        // of EMAIL for BOOKING_CONFIRMED => the in-app row still lands and
        // the WS push still goes, but no email call is made.
        NotificationPreferenceService preferences = defaultPreferences();
        when(preferences.isChannelEffectivelyEnabled(CONSUMER_ID, NotificationType.BOOKING_CONFIRMED, NotificationChannel.EMAIL))
                .thenReturn(false);
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingConfirmed(bookingId);

        verify(emailService, never()).send(anyString(), anyString(), anyString(), anyMap(), any());
        verify(repository, times(1)).save(any(Notification.class));
        verify(messagingTemplate, times(1)).convertAndSend(anyString(), any(WebSocketNotification.class));
    }

    @Test
    void onPaymentStateChangedDoesNotNotifyBookingPartiesForUnknownOrigin() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID paymentIntentId = UUID.randomUUID();
        PaymentIntentDetails intent = new PaymentIntentDetails(paymentIntentId, null, CONSUMER_ID, null,
                "COMPLETED", "UNKNOWN", 1000L, "SAR", null, null, null);
        when(paymentIntentLookupPort.findById(paymentIntentId)).thenReturn(Optional.of(intent));

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verifyNoInteractions(bookingProvider);
        verifyNoInteractions(repository);
    }

    @Test
    void onPaymentStateChangedDeliversSinglePayerNotificationForDeliveryOrigin() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID paymentIntentId = UUID.randomUUID();
        UUID deliveryRequestId = UUID.randomUUID();
        PaymentIntentDetails intent = new PaymentIntentDetails(paymentIntentId, null, CONSUMER_ID, null,
                "COMPLETED", "DELIVERY", 1200L, "SAR", null, null, null, deliveryRequestId, 0L);
        when(paymentIntentLookupPort.findById(paymentIntentId)).thenReturn(Optional.of(intent));

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verify(repository).save(any(Notification.class));
        verifyNoInteractions(bookingProvider);
    }

    @Test
    void onPaymentStateChangedSuppressesEmailForUnsubscribedConsumer() {
        // L22 acceptance criterion 1: the consumer unsubscribed from EMAIL
        // for PAYMENT_STATE => the in-app notification is created, WS is
        // pushed, and NO email call is made for the consumer — while the
        // provider's email still goes (interaction verified).
        NotificationPreferenceService preferences = defaultPreferences();
        when(preferences.isChannelEffectivelyEnabled(CONSUMER_ID, NotificationType.PAYMENT_STATE, NotificationChannel.EMAIL))
                .thenReturn(false);
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        UUID paymentIntentId = create(UUID.class);
        UUID bookingId = create(UUID.class);
        when(paymentIntentLookupPort.findById(paymentIntentId))
                .thenReturn(Optional.of(of(PaymentIntentDetails.class)
                        .set(field(PaymentIntentDetails::paymentIntentId), paymentIntentId)
                        .set(field(PaymentIntentDetails::bookingId), bookingId)
                        .set(field(PaymentIntentDetails::consumerId), CONSUMER_ID)
                        .set(field(PaymentIntentDetails::origin), PaymentIntentDetails.ORIGIN_BOOKING)
                        .create()));
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verify(emailService, never()).send(eq(CONSUMER_EMAIL), anyString(), anyString(), anyMap(), any());
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
        verify(repository, times(2)).save(any(Notification.class));
        verify(messagingTemplate, times(2)).convertAndSend(anyString(), any(WebSocketNotification.class));
    }

    @Test
    void onBookingCreatedSuppressesWebSocketForUnsubscribedRecipients() {
        // L22: WS sends by default and honors an explicit opt-out — both
        // recipients unsubscribed from WS for BOOKING_CREATED => no push at
        // all, while the in-app rows land and both emails still go.
        NotificationPreferenceService preferences = defaultPreferences();
        when(preferences.isChannelEffectivelyEnabled(any(), eq(NotificationType.BOOKING_CREATED), eq(NotificationChannel.WS)))
                .thenReturn(false);
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        UUID bookingId = create(UUID.class);
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onBookingCreated(bookingId);

        verify(messagingTemplate, never()).convertAndSend(anyString(), any(WebSocketNotification.class));
        verify(emailService, times(2)).send(anyString(), anyString(), anyString(), anyMap(), any());
        verify(repository, times(2)).save(any(Notification.class));
    }

    @Test
    void markReadMarksNotificationForOwner() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID userId = create(UUID.class);
        Notification notification = of(Notification.class)
                .set(field(Notification::getRecipientId), userId)
                .set(field(Notification::getType), "BOOKING_CREATED")
                .set(field(Notification::getMessage), "msg")
                .create();
        when(repository.findById(notification.getId())).thenReturn(Optional.of(notification));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);

        NotificationResponse updated = service.markAsRead(notification.getId(), authentication);

        assertThat(updated.read()).isTrue();
    }

    @Test
    void onPaymentStateChangedCreatesNotificationsForConsumerAndProvider() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID paymentIntentId = create(UUID.class);
        UUID bookingId = create(UUID.class);

        when(paymentIntentLookupPort.findById(paymentIntentId))
                .thenReturn(Optional.of(of(PaymentIntentDetails.class)
                        .set(field(PaymentIntentDetails::paymentIntentId), paymentIntentId)
                        .set(field(PaymentIntentDetails::bookingId), bookingId)
                        .set(field(PaymentIntentDetails::consumerId), CONSUMER_ID)
                        .set(field(PaymentIntentDetails::origin), PaymentIntentDetails.ORIGIN_BOOKING)
                        .create()));
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verify(repository, times(2)).save(any(Notification.class));
    }

    @Test
    void markReadThrowsWhenNotFound() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID id = UUID.randomUUID();
        when(repository.findById(id)).thenReturn(Optional.empty());

        org.junit.jupiter.api.Assertions.assertThrows(
                com.marketplace.shared.api.ResourceNotFoundException.class,
                () -> service.markAsRead(id, authentication)
        );
    }

    @Test
    void markReadThrowsAccessDeniedForNonOwnerNonAdmin() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID ownerId = UUID.randomUUID();
        UUID differentUserId = UUID.randomUUID();
        Notification notification = mock(Notification.class);
        when(notification.getRecipientId()).thenReturn(ownerId);
        when(repository.findById(any())).thenReturn(Optional.of(notification));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(differentUserId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.security.access.AccessDeniedException.class,
                () -> service.markAsRead(UUID.randomUUID(), authentication)
        );
    }

    @Test
    void markReadAllowsAdminEvenWhenNotOwner() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID ownerId = UUID.randomUUID();
        UUID differentUserId = UUID.randomUUID();
        Notification notification = mock(Notification.class);
        when(notification.getRecipientId()).thenReturn(ownerId);
        when(repository.findById(any())).thenReturn(Optional.of(notification));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(differentUserId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);

        service.markAsRead(UUID.randomUUID(), authentication);

        verify(notification).markRead();
    }

    @Test
    void onPaymentStateChangedWithEmptyOptionalDoesNothing() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID paymentIntentId = UUID.randomUUID();
        when(paymentIntentLookupPort.findById(paymentIntentId)).thenReturn(Optional.empty());

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verify(repository, never()).save(any());
    }

    @Test
    void getMyNotificationsReturnsPagedNotificationsForCurrentUser() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID userId = UUID.randomUUID();
        var pageable = org.springframework.data.domain.PageRequest.of(0, 20);
        var page = new org.springframework.data.domain.PageImpl<>(
                List.of(Notification.create(userId, "BOOKING_CREATED", "msg")), pageable, 1);
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(repository.findByRecipientIdOrderByCreatedAtDesc(userId, pageable)).thenReturn(page);

        var result = service.getMyNotifications(authentication, pageable);

        assertThat(result.getContent()).hasSize(1);
        assertThat(result.getContent().get(0).recipientId()).isEqualTo(userId);
        assertThat(result.getContent().get(0).type()).isEqualTo("BOOKING_CREATED");
    }

    @Test
    void getUnreadCountCountsOnlyTheCallersUnreadRows() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID userId = UUID.randomUUID();
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(repository.countByRecipientIdAndReadIsFalse(userId)).thenReturn(4L);

        assertThat(service.getUnreadCount(authentication)).isEqualTo(4L);
    }

    @Test
    void onPaymentStateChangedSendsEmailAndWebSocket() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID paymentIntentId = create(UUID.class);
        UUID bookingId = create(UUID.class);

        when(paymentIntentLookupPort.findById(paymentIntentId))
                .thenReturn(Optional.of(of(PaymentIntentDetails.class)
                        .set(field(PaymentIntentDetails::paymentIntentId), paymentIntentId)
                        .set(field(PaymentIntentDetails::bookingId), bookingId)
                        .set(field(PaymentIntentDetails::consumerId), CONSUMER_ID)
                        .set(field(PaymentIntentDetails::origin), PaymentIntentDetails.ORIGIN_BOOKING)
                        .create()));
        when(bookingProvider.getBookingInfo(bookingId)).thenReturn(bookingInfo());

        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        verify(emailService, times(2)).send(anyString(), anyString(), anyString(), anyMap(), any());
        verify(messagingTemplate, times(2)).convertAndSend(anyString(), any(WebSocketNotification.class));
    }

    @Test
    void onLeadReceivedAlertsTheListingProviderUserDirectly() {
        // L34 (realestate systems plan §5): the recipient is the listing's
        // provider id — which lives in the users.id space (the A1/V2 fact,
        // the same seam onBookingCreated uses) — on every channel the
        // default preferences leave on.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID leadId = create(UUID.class);
        UUID listingId = create(UUID.class);

        service.onLeadReceived(leadId, listingId, PROVIDER_ID);

        verify(repository, times(1)).save(any(Notification.class));
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + PROVIDER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    /**
     * Finding 840-1 (CodeRabbit round 2 on #840, P2): every email door must
     * carry an OCCURRENCE delivery key — two distinct occurrences of the same
     * type to the same recipient render byte-identically, and without a key
     * the transport's fallback content-fingerprint collapses them into ONE
     * provider idempotency record (the second email silently never goes out
     * while its event completes as delivered). This pin FAILS on the previous
     * code: these doors called the 4-arg send (no key argument at all), so
     * the 5-arg verify below finds zero invocations.
     */
    @Test
    void unkeyedDoorsCarryOccurrenceDeliveryKeysDistinctOccurrences() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        // LEAD_RECEIVED: two leads on the same listing (the door's own event
        // id is leadId — the fallback fingerprint rendered both identical).
        UUID listingId = create(UUID.class);
        UUID firstLeadId = create(UUID.class);
        UUID secondLeadId = create(UUID.class);
        service.onLeadReceived(firstLeadId, listingId, PROVIDER_ID);
        service.onLeadReceived(secondLeadId, listingId, PROVIDER_ID);

        // ORDER_CONFIRMED: two orders for the same consumer.
        UUID firstOrderId = create(UUID.class);
        UUID secondOrderId = create(UUID.class);
        service.onOrderConfirmed(firstOrderId, CONSUMER_ID);
        service.onOrderConfirmed(secondOrderId, CONSUMER_ID);

        // LOAN_DISPUTED: both parties of one dispute, then a second dispute.
        // The parties are the two lookup-known users (the mock's map answers
        // only CONSUMER_ID/PROVIDER_ID — an unknown user resolves empty and
        // the send leg stays silent by design).
        UUID loanId = create(UUID.class);
        UUID otherLoanId = create(UUID.class);
        UUID firstDisputeId = create(UUID.class);
        UUID secondDisputeId = create(UUID.class);
        // R2: the dispute id — the cycle identity — rides the door; the same
        // dispute redelivered keeps its key, a NEW cycle gets its own.
        service.onLoanDisputed(firstDisputeId, loanId, CONSUMER_ID, PROVIDER_ID);
        service.onLoanDisputed(firstDisputeId, loanId, CONSUMER_ID, PROVIDER_ID);
        service.onLoanDisputed(secondDisputeId, otherLoanId, CONSUMER_ID, PROVIDER_ID);
        // R6 (the 376cc11d round): legacy publications persisted before the
        // disputeId widening deserialize a null disputeId — the loanId
        // restores those events' own cycle identity; the literal "null"
        // must never ride the key (different legacy loans for one recipient
        // would then share one key and Resend would 409 the second mail).
        service.onLoanDisputed(null, loanId, CONSUMER_ID, PROVIDER_ID);
        service.onLoanDisputed(null, otherLoanId, CONSUMER_ID, PROVIDER_ID);

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        // 2 LEAD_RECEIVED + 2 ORDER_CONFIRMED + 10 LOAN_DISPUTED (a
        // redelivered cycle + a new cycle + two legacy cycles, each to BOTH
        // parties) = 14 keyed sends.
        verify(emailService, times(14)).send(anyString(), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(
                "marketplace-email-LEAD_RECEIVED-" + PROVIDER_ID + "-" + firstLeadId,
                "marketplace-email-LEAD_RECEIVED-" + PROVIDER_ID + "-" + secondLeadId,
                "marketplace-email-ORDER_CONFIRMED-" + CONSUMER_ID + "-" + firstOrderId,
                "marketplace-email-ORDER_CONFIRMED-" + CONSUMER_ID + "-" + secondOrderId,
                // one dispute, both parties: two distinct recipient keys
                "marketplace-email-LOAN_DISPUTED-" + CONSUMER_ID + "-" + firstDisputeId,
                "marketplace-email-LOAN_DISPUTED-" + PROVIDER_ID + "-" + firstDisputeId,
                // the SAME dispute redelivered: the SAME keys (retry dedup)
                "marketplace-email-LOAN_DISPUTED-" + CONSUMER_ID + "-" + firstDisputeId,
                "marketplace-email-LOAN_DISPUTED-" + PROVIDER_ID + "-" + firstDisputeId,
                // a NEW dispute cycle: its own keys
                "marketplace-email-LOAN_DISPUTED-" + CONSUMER_ID + "-" + secondDisputeId,
                "marketplace-email-LOAN_DISPUTED-" + PROVIDER_ID + "-" + secondDisputeId,
                // R6 legacy: null disputeId falls back to the loanId — the
                // two legacy loans keep DISTINCT keys, never "null"
                "marketplace-email-LOAN_DISPUTED-" + CONSUMER_ID + "-" + loanId,
                "marketplace-email-LOAN_DISPUTED-" + PROVIDER_ID + "-" + loanId,
                "marketplace-email-LOAN_DISPUTED-" + CONSUMER_ID + "-" + otherLoanId,
                "marketplace-email-LOAN_DISPUTED-" + PROVIDER_ID + "-" + otherLoanId);
        // None of these doors may fall back to the transport's content
        // fingerprint (a null key): every captured key is non-null and
        // prefixed with the house format.
        assertThat(deliveryKeys.getAllValues()).allSatisfy(key ->
                assertThat(key).startsWith("marketplace-email-").doesNotContain("null"));
    }

    @Test
    void paymentStateKeysCarryTheRawStateNeverTheLocalizedWord() {
        // R4 (the CodeRabbit round on 376cc11d, Major): the localized
        // stateWord (PLATFORM_LOCALE is Arabic — "مكتمل") must NEVER ride the
        // idempotency key: Java 25's JdkClientHttpRequestFactory rejects a
        // non-ASCII header value before the send, so the payment-state email
        // would die before dispatch and abort the WebSocket/Push legs after
        // it. The key carries the RAW state: two transitions on one intent
        // are two distinct occurrences; a retry of the same transition keeps
        // one key.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        UUID paymentIntentId = create(UUID.class);
        UUID adCampaignId = create(UUID.class);
        when(paymentIntentLookupPort.findById(paymentIntentId))
                .thenReturn(Optional.of(of(com.marketplace.shared.api.PaymentIntentDetails.class)
                        .set(field(com.marketplace.shared.api.PaymentIntentDetails::paymentIntentId), paymentIntentId)
                        .set(field(com.marketplace.shared.api.PaymentIntentDetails::consumerId), CONSUMER_ID)
                        .set(field(com.marketplace.shared.api.PaymentIntentDetails::origin),
                                com.marketplace.shared.api.PaymentIntentDetails.ORIGIN_AD)
                        .set(field(com.marketplace.shared.api.PaymentIntentDetails::adCampaignId), adCampaignId).create()));

        service.onPaymentStateChanged(paymentIntentId, "PENDING");
        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");
        service.onPaymentStateChanged(paymentIntentId, "COMPLETED");

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(3)).send(anyString(), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(
                "marketplace-email-PAYMENT_STATE-" + CONSUMER_ID + "-" + paymentIntentId + "-PENDING",
                "marketplace-email-PAYMENT_STATE-" + CONSUMER_ID + "-" + paymentIntentId + "-COMPLETED",
                // the SAME transition retried: the SAME key (retry dedup)
                "marketplace-email-PAYMENT_STATE-" + CONSUMER_ID + "-" + paymentIntentId + "-COMPLETED");

        // The R4 law itself: every key is pure ASCII (header-safe for the
        // idempotency transport) and carries none of the localized word.
        String localizedWord = new NotificationTextSource()
                .paymentStateWord("COMPLETED", NotificationTextSource.PLATFORM_LOCALE);
        assertThat(deliveryKeys.getAllValues()).allSatisfy(key -> {
            assertThat(key.chars().allMatch(c -> c < 128))
                    .as("the idempotency key is pure ASCII (Java 25 header law): %s", key).isTrue();
            assertThat(key).doesNotContain(localizedWord);
        });
    }

    @Test
    void membershipVerificationKeysDistinguishSeparateMemberships() {
        // R5 (the CodeRabbit round on 376cc11d): a member who leaves and
        // rejoins is a NEW membership (a new membershipId); within 24h
        // Resend would dedup the second verification email into the first
        // if the key rode only userId+locationId. The membershipId rides
        // the key; the same grant redelivered keeps one key.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        UUID locationId = create(UUID.class);
        UUID firstMembershipId = create(UUID.class);
        UUID secondMembershipId = create(UUID.class);

        service.onVerificationGranted(firstMembershipId, CONSUMER_ID, locationId);
        service.onVerificationGranted(secondMembershipId, CONSUMER_ID, locationId);
        service.onVerificationGranted(secondMembershipId, CONSUMER_ID, locationId);

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(3)).send(anyString(), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(
                "marketplace-email-MEMBERSHIP_VERIFIED-" + CONSUMER_ID + "-" + firstMembershipId,
                "marketplace-email-MEMBERSHIP_VERIFIED-" + CONSUMER_ID + "-" + secondMembershipId,
                // the SAME grant redelivered: the SAME key (retry dedup)
                "marketplace-email-MEMBERSHIP_VERIFIED-" + CONSUMER_ID + "-" + secondMembershipId);
    }

    @Test
    void commentAndReactionKeysDistinguishIndependentOccurrences() {
        // R7/R8 (the CodeRabbit round on dc984abf): two members commenting
        // on — or thanking — the same post share the MESSAGE's shape but are
        // two independent occurrences; a key riding only postId would have
        // Resend return the first mail's result for the second within 24h.
        // The comment/reaction row's OWN id is the occurrence identity; the
        // same occurrence redelivered keeps its key.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        UUID postId = create(UUID.class);
        UUID postAuthorId = PROVIDER_ID;
        UUID firstCommentId = create(UUID.class);
        UUID secondCommentId = create(UUID.class);
        UUID firstReactionId = create(UUID.class);
        UUID secondReactionId = create(UUID.class);

        service.onPostCommented(postId, firstCommentId, postAuthorId);
        service.onPostCommented(postId, secondCommentId, postAuthorId);
        service.onPostCommented(postId, secondCommentId, postAuthorId);
        service.onPostReacted(postId, firstReactionId, postAuthorId);
        service.onPostReacted(postId, secondReactionId, postAuthorId);

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(5)).send(anyString(), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(
                "marketplace-email-POST_COMMENTED-" + postAuthorId + "-" + firstCommentId,
                "marketplace-email-POST_COMMENTED-" + postAuthorId + "-" + secondCommentId,
                // the SAME comment redelivered: the SAME key (retry dedup)
                "marketplace-email-POST_COMMENTED-" + postAuthorId + "-" + secondCommentId,
                "marketplace-email-POST_REACTED-" + postAuthorId + "-" + firstReactionId,
                "marketplace-email-POST_REACTED-" + postAuthorId + "-" + secondReactionId);
    }

    @Test
    void legacyNullOccurrenceDeliveryDeclinesTheKeyToTheTransportFallback() {
        // CodeRabbit full review on 41b2432ac5 (finding 3) + the R6 law + round 5
        // (2026-12-01): publications persisted BEFORE this PR widened the community
        // events deserialize commentId/reactionId as null on a registry replay. A
        // null occurrence id must NEVER be stringified into the key — "…-null"
        // would collapse distinct legacy occurrences into one false shared
        // identity. The delivery declines the caller key entirely: the transport
        // sends the request with NO Idempotency-Key header (a keyless request is
        // never deduped by Resend), so two INDEPENDENT legacy facts that render
        // identically each get their email — the retired content fingerprint
        // collapsed them into one provider record and silently dropped the second
        // email within 24h.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        UUID postId = create(UUID.class);

        // the law itself: a null occurrence id declines the key outright
        assertThat(NotificationService.deliveryKey("POST_COMMENTED", PROVIDER_ID, (Object) null)).isNull();
        assertThat(NotificationService.deliveryKey("POST_COMMENTED", PROVIDER_ID, postId, (Object) null)).isNull();
        assertThat(NotificationService.deliveryKey("POST_COMMENTED", PROVIDER_ID, postId)).isNotNull();

        // the two widened event legs behave the same through the full path
        service.onPostCommented(postId, null, PROVIDER_ID);
        service.onPostReacted(postId, null, PROVIDER_ID);

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(2)).send(anyString(), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(null, null);
    }

    @Test
    void onPostCommentedAlertsThePostAuthorOnEveryDefaultChannel() {
        // L42 (neighborhood community plan §5): the recipient is the post's
        // author id — the users.id space, the same seam onLeadReceived uses.
        // The self-comment skip is the LISTENER's policy; this method
        // delivers unconditionally, so the delivery contract stays one
        // shape for every caller.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID postId = create(UUID.class);

        service.onPostCommented(postId, create(UUID.class), PROVIDER_ID);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("POST_COMMENTED");
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + PROVIDER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    @Test
    void onNewListingInNeighborhoodAlertsTheMemberOnEveryDefaultChannel() {
        // L46 (neighborhood community plan §5): the recipient is the
        // membership's user id — the users.id space, the same seam
        // onSavedSearchMatch uses. The publisher's own exclusion is the
        // COMMUNITY side's bridge policy; this method delivers
        // unconditionally, so the delivery contract stays one shape for
        // every caller.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID listingId = create(UUID.class);

        service.onNewListingInNeighborhood(PROVIDER_ID, listingId);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("NEW_LISTING_IN_NEIGHBORHOOD");
        assertThat(saved.getValue().getMessage()).contains(listingId.toString());
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + PROVIDER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    @Test
    void onContentModeratedAlertsTheContentAuthorOnEveryDefaultChannel() {
        // L45 (neighborhood community plan §5): the recipient is the
        // moderated content's author id — the users.id space, the same
        // seam onPostCommented uses. The one-real-hide-one-alert policy
        // is the COMMUNITY side's resolve command's; this method delivers
        // unconditionally, so the delivery contract stays one shape for
        // every caller.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID targetId = create(UUID.class);

        service.onContentModerated(PROVIDER_ID, "POST", targetId);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("CONTENT_MODERATED");
        // B-11: the community vocabulary word renders in Arabic at the
        // platform locale — the pre-B-11 English literal is the default
        // bundle's own entry (proven in NotificationTextSourceTest).
        assertThat(saved.getValue().getMessage())
                .isEqualTo("تمت مراجعة منشور الخاص بك: " + targetId);
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + PROVIDER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    @Test
    void onPostReactedAlertsThePostAuthorOnEveryDefaultChannel() {
        // L47 (the Nextdoor-2026 completeness wave — gap #1, the reactions
        // layer): the recipient is the thanked post's author id — the
        // users.id space, the same seam onPostCommented uses. The
        // self-thank skip is the LISTENER's policy; this method delivers
        // unconditionally, so the delivery contract stays one shape for
        // every caller.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID postId = create(UUID.class);

        service.onPostReacted(postId, create(UUID.class), PROVIDER_ID);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("POST_REACTED");
        assertThat(saved.getValue().getMessage()).contains(postId.toString());
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + PROVIDER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(PROVIDER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    @Test
    void onFollowedProviderNewListingAlertsTheFollowerOnEveryDefaultChannel() {
        // W4 (yelp-level plan §5 — G21): the recipient is the follower's
        // user id — the users.id space, the same seam
        // onNewListingInNeighborhood uses. The exactly-once scoping is the
        // IDENTITY side's bridge + alert ledger; this method delivers
        // unconditionally, so the delivery contract stays one shape for
        // every caller.
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID listingId = create(UUID.class);

        service.onFollowedProviderNewListing(CONSUMER_ID, listingId);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("FOLLOWED_PROVIDER_NEW_LISTING");
        assertThat(saved.getValue().getMessage()).contains(listingId.toString());
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + CONSUMER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(CONSUMER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    @Test
    void onFollowedProviderNewListingHonorsTheFollowerPreferenceOptOut() {
        // The plan's W4 acceptance: "المتابعة تطلق تنبيهًا واحدًا محترمًا
        // للتفضيل" — the L22 matrix gates the push channels per
        // (follower, FOLLOWED_PROVIDER_NEW_LISTING, channel); the in-app
        // row always lands (the roadmap's "inside the app always").
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationPreferenceService preferences = mock(NotificationPreferenceService.class);
        when(preferences.isChannelEffectivelyEnabled(any(), any(), any())).thenReturn(true);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.FOLLOWED_PROVIDER_NEW_LISTING),
                eq(NotificationChannel.EMAIL))).thenReturn(false);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.FOLLOWED_PROVIDER_NEW_LISTING),
                eq(NotificationChannel.WS))).thenReturn(false);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        service.onFollowedProviderNewListing(CONSUMER_ID, create(UUID.class));

        verify(repository, times(1)).save(any(Notification.class));
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(WebSocketNotification.class));
        verify(emailService, never()).send(anyString(), anyString(), anyString(), anyMap(), any());
    }

    /**
     * B-07 (compliance plan 0.8 — the measured defect §3.4-6): delete one
     * notification — the owner's own row leaves the feed (the soft delete
     * on the BaseEntity, so the audit trace survives).
     */
    @Test
    void deleteRemovesTheOwnersNotification() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID userId = create(UUID.class);
        Notification notification = of(Notification.class)
                .set(field(Notification::getRecipientId), userId)
                .set(field(Notification::getType), "BOOKING_CREATED")
                .set(field(Notification::getMessage), "msg")
                .create();
        when(repository.findById(notification.getId())).thenReturn(Optional.of(notification));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);

        service.delete(notification.getId(), authentication);

        verify(repository).delete(notification);
    }

    /**
     * B-07 (0.8): the delete ownership discipline is markRead's — someone
     * else's notification is a 403, and no delete happens.
     */
    @Test
    void deleteThrowsAccessDeniedForNonOwnerNonAdmin() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID ownerId = UUID.randomUUID();
        UUID differentUserId = UUID.randomUUID();
        Notification notification = mock(Notification.class);
        when(notification.getRecipientId()).thenReturn(ownerId);
        when(repository.findById(any())).thenReturn(Optional.of(notification));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(differentUserId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        org.junit.jupiter.api.Assertions.assertThrows(
                org.springframework.security.access.AccessDeniedException.class,
                () -> service.delete(UUID.randomUUID(), authentication)
        );
        verify(repository, never()).delete(any(Notification.class));
    }

    /**
     * B-07 (0.8): the clear-all — one bulk UPDATE over the CALLER's unread
     * rows; the count comes back for the badge's immediate reconciliation.
     */
    @Test
    void markAllAsReadBulkUpdatesTheCallersRows() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mock(UserLookupPort.class);
        Authentication authentication = mock(Authentication.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.empty());

        UUID userId = create(UUID.class);
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(repository.markAllAsReadByRecipientId(userId)).thenReturn(7);

        int marked = service.markAllAsRead(authentication);

        assertThat(marked).isEqualTo(7);
        verify(repository).markAllAsReadByRecipientId(userId);
    }

    /**
     * A-04: password-reset delivery must replay the immutable expiry
     * instant and an opaque occurrence key. The raw reset link is a bearer
     * credential and must never be copied into the provider header.
     */
    @Test
    void onPasswordResetRequestedReusesTheImmutableExpiryAndOpaqueDeliveryKey() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        UUID userId = CONSUMER_ID;
        String resetLink = "https://example.test/reset";
        Instant expiresAt = Instant.parse("2026-11-21T12:30:00Z");
        String expectedExpiry = "2026-11-21T12:30:00Z";

        service.onPasswordResetRequested(userId, "Consumer", resetLink, expiresAt);
        service.onPasswordResetRequested(userId, "Consumer", resetLink, expiresAt);

        org.mockito.ArgumentCaptor<Map> variables =
                org.mockito.ArgumentCaptor.forClass(Map.class);
        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(2)).send(eq(CONSUMER_EMAIL), eq("Reset Your Password"),
                eq("email/password-reset"), variables.capture(), deliveryKeys.capture());

        assertThat(variables.getAllValues()).containsExactly(
                Map.of("name", "Consumer", "resetLink", resetLink, "expiresAtUtc", expectedExpiry),
                Map.of("name", "Consumer", "resetLink", resetLink, "expiresAtUtc", expectedExpiry));
        assertThat(deliveryKeys.getAllValues()).hasSize(2).containsOnly(deliveryKeys.getAllValues().get(0));
        assertThat(deliveryKeys.getValue()).doesNotContain("example.test");
        assertThat(deliveryKeys.getValue()).contains("marketplace-email-PASSWORD_RESET-" + userId);
    }

    /**
     * A-02: email verification retries use an opaque provider key; the
     * bearer link belongs only in the rendered email body.
     */
    @Test
    void onEmailVerificationRequestedKeepsTheBearerLinkOutOfTheProviderKey() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.empty(), Optional.of(emailService));

        String verificationLink = "https://example.test/verify";
        service.onEmailVerificationRequested(CONSUMER_ID, "Consumer", verificationLink);
        service.onEmailVerificationRequested(CONSUMER_ID, "Consumer", verificationLink);

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(2)).send(eq(CONSUMER_EMAIL),
                eq("Welcome to Marketplace — verify your email"), eq("email/welcome"),
                anyMap(), deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).hasSize(2).containsOnly(deliveryKeys.getAllValues().get(0));
        assertThat(deliveryKeys.getValue()).doesNotContain("example.test");
    }

    /**
     * B-08: two messages in one conversation are distinct delivery
     * occurrences even when their notification text is identical.
     */
    @Test
    void onMessageReceivedUsesMessageIdentityForEmailDelivery() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID conversationId = create(UUID.class);
        UUID firstMessageId = create(UUID.class);
        UUID secondMessageId = create(UUID.class);

        service.onMessageReceived(firstMessageId, conversationId, CONSUMER_ID);
        // A Modulith resubmission of the same event retains its occurrence key.
        service.onMessageReceived(firstMessageId, conversationId, CONSUMER_ID);
        // A different message in the same conversation gets its own key.
        service.onMessageReceived(secondMessageId, conversationId, CONSUMER_ID);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(3)).save(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(notification -> {
            assertThat(notification.getType()).isEqualTo("MESSAGE_RECEIVED");
            assertThat(notification.getMessage()).contains(conversationId.toString());
        });
        verify(messagingTemplate, times(3)).convertAndSend(
                eq("/topic/notifications/" + CONSUMER_ID), any(WebSocketNotification.class));

        org.mockito.ArgumentCaptor<String> deliveryKeys =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(emailService, times(3)).send(eq(CONSUMER_EMAIL), anyString(), anyString(), anyMap(),
                deliveryKeys.capture());
        assertThat(deliveryKeys.getAllValues()).containsExactly(
                "marketplace-email-MESSAGE_RECEIVED-" + CONSUMER_ID + "-" + conversationId + "-" + firstMessageId,
                "marketplace-email-MESSAGE_RECEIVED-" + CONSUMER_ID + "-" + conversationId + "-" + firstMessageId,
                "marketplace-email-MESSAGE_RECEIVED-" + CONSUMER_ID + "-" + conversationId + "-" + secondMessageId);
        assertThat(deliveryKeys.getAllValues().get(0))
                .isEqualTo(deliveryKeys.getAllValues().get(1))
                .isNotEqualTo(deliveryKeys.getAllValues().get(2));
    }

    /**
     * B-08 (0.10): the recipient's preference opt-out — the L22 matrix
     * gates the push channels per (recipient, MESSAGE_RECEIVED, channel);
     * the in-app row always lands ("inside the app always").
     */
    @Test
    void onMessageReceivedHonorsTheRecipientPreferenceOptOut() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationPreferenceService preferences = mock(NotificationPreferenceService.class);
        when(preferences.isChannelEffectivelyEnabled(any(), any(), any())).thenReturn(true);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.MESSAGE_RECEIVED),
                eq(NotificationChannel.EMAIL))).thenReturn(false);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.MESSAGE_RECEIVED),
                eq(NotificationChannel.WS))).thenReturn(false);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        service.onMessageReceived(create(UUID.class), create(UUID.class), CONSUMER_ID);

        verify(repository, times(1)).save(any(Notification.class));
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(WebSocketNotification.class));
        verify(emailService, never()).send(anyString(), anyString(), anyString(), anyMap(), any());
    }

    /**
     * B-17 (compliance plan C.9 — the trust &amp; verification sidecar):
     * the member's VERIFIED notification — the in-app row always lands
     * (the neighborhood id in the message body, the Arabic composition
     * riding the B-11 channel), the push channels ride the L22 matrix
     * with the defaults on. The handler itself is wired to the
     * MembershipVerificationGrantedEvent listener (LANDED — the event
     * type's cross-module placement — the B-08/CR-4 flow verbatim).
     */
    @Test
    void onVerificationGrantedDeliversTheVerifiedNotification() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID locationId = create(UUID.class);

        service.onVerificationGranted(create(UUID.class), CONSUMER_ID, locationId);

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("MEMBERSHIP_VERIFIED");
        assertThat(saved.getValue().getMessage()).contains(locationId.toString());
        assertThat(saved.getValue().getMessage()).contains("تم توثيق عضويتك");
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + CONSUMER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(CONSUMER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    /**
     * B-17 (C.9): the member's preference opt-out — the L22 matrix gates
     * the push channels per (recipient, MEMBERSHIP_VERIFIED, channel);
     * the in-app row always lands ("inside the app always").
     */
    @Test
    void onVerificationGrantedHonorsTheMemberPreferenceOptOut() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationPreferenceService preferences = mock(NotificationPreferenceService.class);
        when(preferences.isChannelEffectivelyEnabled(any(), any(), any())).thenReturn(true);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.MEMBERSHIP_VERIFIED),
                eq(NotificationChannel.EMAIL))).thenReturn(false);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.MEMBERSHIP_VERIFIED),
                eq(NotificationChannel.WS))).thenReturn(false);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        service.onVerificationGranted(create(UUID.class), CONSUMER_ID, create(UUID.class));

        verify(repository, times(1)).save(any(Notification.class));
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(WebSocketNotification.class));
        verify(emailService, never()).send(anyString(), anyString(), anyString(), anyMap(), any());
    }

    /**
     * B-17 (compliance plan C.9): the REPORTER's adjudication
     * notification — the in-app row always lands with the composed
     * Arabic adjudication text (the target word and the outcome word
     * rendered through the bundle's vocabulary channel, the target id
     * carried as the fact), the push channels ride the L22 matrix with
     * the defaults on. The handler itself is wired to the
     * ContentReportResolvedEvent listener (LANDED — the B-08/CR-4 flow
     * verbatim).
     */
    @Test
    void onReportResolvedDeliversTheAdjudicationNotification() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService));

        UUID targetId = create(UUID.class);

        service.onReportResolved(CONSUMER_ID, "POST", targetId, "RESOLVED");

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getType()).isEqualTo("REPORT_RESOLVED");
        assertThat(saved.getValue().getMessage()).contains("منشور");
        assertThat(saved.getValue().getMessage()).contains("تم اتخاذ إجراء");
        assertThat(saved.getValue().getMessage()).contains(targetId.toString());
        verify(messagingTemplate, times(1)).convertAndSend(
                eq("/topic/notifications/" + CONSUMER_ID), any(WebSocketNotification.class));
        verify(emailService, times(1)).send(eq(CONSUMER_EMAIL), anyString(), anyString(), anyMap(), any());
    }

    /**
     * B-17 (C.9): the reporter's preference opt-out — the L22 matrix
     * gates the push channels per (reporter, REPORT_RESOLVED, channel);
     * the in-app row always lands. The DISMISSED outcome word renders
     * through the same vocabulary channel (every outcome is the
     * reporter's journey's arrival).
     */
    @Test
    void onReportResolvedHonorsTheReporterPreferenceOptOut() {
        NotificationRepository repository = mock(NotificationRepository.class);
        BookingParticipantProvider bookingProvider = mock(BookingParticipantProvider.class);
        PaymentIntentLookupPort paymentIntentLookupPort = mock(PaymentIntentLookupPort.class);
        CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
        UserLookupPort userLookupPort = mockUserLookup();
        SimpMessagingTemplate messagingTemplate = mock(SimpMessagingTemplate.class);
        com.marketplace.shared.email.EmailSender emailService = mock(com.marketplace.shared.email.EmailSender.class);
        NotificationPreferenceService preferences = mock(NotificationPreferenceService.class);
        when(preferences.isChannelEffectivelyEnabled(any(), any(), any())).thenReturn(true);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.REPORT_RESOLVED),
                eq(NotificationChannel.EMAIL))).thenReturn(false);
        when(preferences.isChannelEffectivelyEnabled(eq(CONSUMER_ID), eq(NotificationType.REPORT_RESOLVED),
                eq(NotificationChannel.WS))).thenReturn(false);
        NotificationService service = createService(repository, bookingProvider, paymentIntentLookupPort,
                currentUserProvider, userLookupPort, Optional.of(messagingTemplate), Optional.of(emailService),
                preferences);

        service.onReportResolved(CONSUMER_ID, "COMMENT", create(UUID.class), "DISMISSED");

        org.mockito.ArgumentCaptor<Notification> saved =
                org.mockito.ArgumentCaptor.forClass(Notification.class);
        verify(repository, times(1)).save(saved.capture());
        assertThat(saved.getValue().getMessage()).contains("تم رفض البلاغ");
        verify(messagingTemplate, never()).convertAndSend(anyString(), any(WebSocketNotification.class));
        verify(emailService, never()).send(anyString(), anyString(), anyString(), anyMap(), any());
    }
}
