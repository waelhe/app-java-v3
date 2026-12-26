package com.marketplace.booking;

import com.marketplace.shared.api.AvailabilityPort;
import com.marketplace.shared.api.EffectivePricePort;
import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ContextConfiguration;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit.jupiter.SpringExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(SpringExtension.class)
@ContextConfiguration(classes = { BookingService.class })
@EnableMethodSecurity(proxyTargetClass = true)
class BookingServiceSecurityTest {

    @Autowired
    private BookingService bookingService;

    @MockitoBean
    private BookingRepository bookingRepository;

    @MockitoBean
    private CurrentUserProvider currentUserProvider;

    @MockitoBean
    private ApplicationEventPublisher eventPublisher;

    @MockitoBean
    private ListingPriceProvider listingPriceProvider;

    @MockitoBean
    private AvailabilityPort availabilityPort;

    /** L26: the effective-price seam the booking total derivation consumes. */
    @MockitoBean
    private EffectivePricePort effectivePricePort;

    /**
     * Row 14 (the part-3 security carry, merged with #744): the window's
     * cancel critical section takes the PostgreSQL advisory transaction
     * lock through {@code JdbcTemplate} before releasing the slot — the
     * seventh constructor collaborator this slice must provide. The mock's
     * default (an empty lock answer) is exactly the no-op the lock query
     * needs: the section opens, {@code cancel} proceeds.
     */
    @MockitoBean
    private org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    /**
     * F-003: the booking's payment-proof seam — the eighth constructor
     * collaborator. Defaulted to settled in the gate's own test below; the
     * completion test stubs the settled fact, the security cases that never
     * reach the gate leave the honest default.
     */
    @MockitoBean
    private com.marketplace.shared.api.PaymentIntentLookupPort paymentIntentLookupPort;

    @Test
    @WithMockUser(roles = "USER")
    void create_whenNotConsumer_thenAccessDenied() {
        assertThatExceptionOfType(AccessDeniedException.class).isThrownBy(
                () -> bookingService.create(UUID.randomUUID(), UUID.randomUUID(), Instant.now(), Instant.now(), "notes"));
    }

    @Test
    @WithMockUser(roles = "CONSUMER")
    void confirm_whenNotProviderOrAdmin_thenAccessDenied() {
        assertThatExceptionOfType(AccessDeniedException.class).isThrownBy(
                () -> bookingService.confirm(UUID.randomUUID(), null));
    }

    @Test
    @WithMockUser(roles = "USER")
    void cancel_whenNotConsumerOrProvider_thenAccessDenied() {
        assertThatExceptionOfType(AccessDeniedException.class).isThrownBy(
                () -> bookingService.cancel(UUID.randomUUID(), null));
    }

    @Test
    @WithMockUser(roles = "USER")
    void complete_whenNotProviderOrAdmin_thenAccessDenied() {
        assertThatExceptionOfType(AccessDeniedException.class).isThrownBy(
                () -> bookingService.complete(UUID.randomUUID(), null));
    }

    @Test
    @WithMockUser(roles = "CONSUMER", username = "consumer")
    void create_whenConsumer_thenInvokes() {
        UUID consumerId = UUID.randomUUID();
        UUID listingId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Instant startsAt = Instant.parse("2026-09-01T10:00:00Z");
        Instant endsAt = Instant.parse("2026-09-01T11:00:00Z");
        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingPriceProvider.ListingInfo(providerId, 1000L));
        when(availabilityPort.isAvailable(providerId, startsAt, endsAt)).thenReturn(true);
        when(availabilityPort.hasExactAvailableSlot(providerId, startsAt, endsAt)).thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Booking result = bookingService.create(consumerId, listingId, startsAt, endsAt, "notes");

        assertThat(result.getStatus()).isEqualTo(BookingStatus.PENDING);
        verify(bookingRepository).save(any(Booking.class));
    }

    @Test
    @WithMockUser(roles = "PROVIDER", username = "provider")
    void confirm_whenProvider_thenInvokes() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        UUID consumerId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Instant startsAt = Instant.parse("2026-09-01T10:00:00Z");
        Instant endsAt = Instant.parse("2026-09-01T11:00:00Z");
        Booking booking = Booking.create(consumerId, providerId, UUID.randomUUID(), 1000L, startsAt, endsAt, "notes");
        UUID bookingId = booking.getId();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(any(Authentication.class))).thenReturn(providerId);

        Booking result = bookingService.confirm(bookingId, authentication);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CONFIRMED);
        // R2: the booking claims the slot in its own name — the id is the
        // ownership argument (comprehensive-review-ar-fix plan §4/R2).
        verify(availabilityPort).bookSlot(providerId, startsAt, endsAt, bookingId);
    }

    @Test
    @WithMockUser(roles = "PROVIDER", username = "provider")
    void complete_whenProvider_thenInvokes() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        UUID consumerId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Booking booking = Booking.create(consumerId, providerId, UUID.randomUUID(), 1000L,
                Instant.parse("2026-09-01T10:00:00Z"), Instant.parse("2026-09-01T11:00:00Z"), "notes");
        booking.confirm();
        UUID bookingId = booking.getId();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(any(Authentication.class))).thenReturn(providerId);
        // F-003: the settled payment fact — the completion gate's open door.
        when(paymentIntentLookupPort.isBookingPayableSettled(bookingId)).thenReturn(true);

        Booking result = bookingService.complete(bookingId, authentication);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.COMPLETED);
    }

    @Test
    @WithMockUser(roles = "CONSUMER", username = "consumer")
    void cancel_whenConsumer_thenInvokes() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        UUID consumerId = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Instant startsAt = Instant.parse("2026-09-01T10:00:00Z");
        Instant endsAt = Instant.parse("2026-09-01T11:00:00Z");
        Booking booking = Booking.create(consumerId, providerId, UUID.randomUUID(), 1000L, startsAt, endsAt, "notes");
        UUID bookingId = booking.getId();
        when(bookingRepository.findById(bookingId)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(any(Authentication.class))).thenReturn(consumerId);

        Booking result = bookingService.cancel(bookingId, authentication);

        assertThat(result.getStatus()).isEqualTo(BookingStatus.CANCELLED);
        // R2: the release carries this booking's id — only its own hold frees.
        verify(availabilityPort).releaseSlot(providerId, startsAt, endsAt, bookingId, null);
    }
}
