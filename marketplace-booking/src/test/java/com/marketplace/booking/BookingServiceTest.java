package com.marketplace.booking;

import com.marketplace.shared.api.AvailabilityPort;
import com.marketplace.shared.api.BookingConfirmedEvent;
import com.marketplace.shared.api.EffectivePricePort;
import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.ListingPriceProvider.ListingInfo;
import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.security.CurrentUserProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.Authentication;

import org.instancio.Instancio;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;

import static org.instancio.Select.field;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BookingServiceTest {

    private final BookingRepository bookingRepository = mock(BookingRepository.class);
    private final CurrentUserProvider currentUserProvider = mock(CurrentUserProvider.class);
    private final ApplicationEventPublisher eventPublisher = mock(ApplicationEventPublisher.class);
    private final ListingPriceProvider listingPriceProvider = mock(ListingPriceProvider.class);
    private final AvailabilityPort availabilityPort = mock(AvailabilityPort.class);
    /**
     * F-003: the booking's payment-proof seam. Defaulted to settled — the
     * pre-F-003 assertions (a confirmed booking completes) stay
     * byte-identical; the dedicated refusal test stubs the unpaid fact.
     */
    private final com.marketplace.shared.api.PaymentIntentLookupPort paymentIntentLookupPort =
            mock(com.marketplace.shared.api.PaymentIntentLookupPort.class);
    /**
     * L26: the effective-price seam mock. Defaulted to the FLAT base — the
     * port's no-calendar answer — so every pre-L26 assertion stays
     * byte-identical (the roadmap's backward-compatibility criterion);
     * dedicated tests stub it per scenario.
     */
    private final EffectivePricePort effectivePricePort = mock(EffectivePricePort.class);
    private final Authentication authentication = mock(Authentication.class);
    /**
     * Row 14 (agent findings 2026-10-26 14:33 export): the per-window
     * cancellation advisory lock's executor — a no-op stub (the unit tests
     * assert the booking logic, not the serialization; the concurrency
     * contract rides the real statement in CI).
     */
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate =
            mock(org.springframework.jdbc.core.JdbcTemplate.class);
    private BookingService service;

    @BeforeEach
    void setUp() {
        when(effectivePricePort.calculateBookingTotalCents(any(), anyLong(), any(), any()))
                .thenAnswer(inv -> inv.getArgument(1));
        service = new BookingService(bookingRepository, currentUserProvider, eventPublisher,
                listingPriceProvider, availabilityPort, effectivePricePort, paymentIntentLookupPort,
                jdbcTemplate);
    }

    @Test
    void create_refusesAnIneligibleProviderBeforeAnySlotFactIsRead() {
        // CodeRabbit review round on #741's part 4 (2026-10-28, Major —
        // Functional Correctness): the demand path's own eligibility gate.
        // A suspended provider with a previously-open slot must not accept
        // a PENDING booking that confirm could then only refuse — the
        // port's requireEligibleProvider answers the honest 409 at creation
        // itself, before the pure slot facts are even read.
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant now = Instant.now();

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L));
        org.mockito.Mockito.doThrow(new ConflictException(
                "Provider eligibility required: a verified profile alone receives bookable demand"))
                .when(availabilityPort).requireEligibleProvider(providerId);

        org.junit.jupiter.api.Assertions.assertThrows(ConflictException.class,
                () -> service.create(consumerId, listingId, now, now.plusSeconds(3600), "notes"));
        org.mockito.Mockito.verify(availabilityPort, org.mockito.Mockito.never())
                .isAvailable(providerId, now, now.plusSeconds(3600));
        org.mockito.Mockito.verify(bookingRepository, org.mockito.Mockito.never()).save(any(Booking.class));
    }

    @Test
    void create_setsStatusToPending() {
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant now = Instant.now();

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L));
        when(availabilityPort.isAvailable(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(availabilityPort.hasExactAvailableSlot(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking booking = service.create(consumerId, listingId, now, now.plusSeconds(3600), "test notes");

        assertEquals(BookingStatus.PENDING, booking.getStatus());
        assertEquals(consumerId, booking.getConsumerId());
        assertEquals(providerId, booking.getProviderId());
        assertEquals(5000L, booking.getPriceCents());
    }

    @Test
    void create_carriesListingCurrency_roadmapB4() {
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant now = Instant.now();

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L, "USD"));
        when(availabilityPort.isAvailable(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(availabilityPort.hasExactAvailableSlot(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking booking = service.create(consumerId, listingId, now, now.plusSeconds(3600), "test notes");

        assertEquals("USD", booking.getCurrency());
    }

    @Test
    void create_legacyListingInfo_defaultsToSar_thePreB4Contract() {
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant now = Instant.now();

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L));
        when(availabilityPort.isAvailable(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(availabilityPort.hasExactAvailableSlot(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking booking = service.create(consumerId, listingId, now, now.plusSeconds(3600), "test notes");

        assertEquals("SAR", booking.getCurrency());
    }

    /**
     * L26 (feature-expansion roadmap §5): the booking total is the port's
     * answer for the stay window, not the static listing price — the change
     * contract "BookingService.create يشتق الإجمالي عبر PricingService بالسعر
     * الفعّال لكل يوم". The window passed to the port is exactly the booking
     * window ([startsAt, endsAt) — the same convention as L27).
     */
    @Test
    void create_storesTheEffectiveWindowTotal_theL26Contract() {
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant startsAt = Instant.parse("2026-01-15T14:00:00Z");
        Instant endsAt = Instant.parse("2026-01-18T11:00:00Z");

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L));
        when(availabilityPort.isAvailable(providerId, startsAt, endsAt)).thenReturn(true);
        // B4 (merged on top of L26): create() now also requires an exact open
        // slot — same stub every other create-path test carries, so the L26
        // assertion (total = the port's window answer) stays the contract
        // under test, unaffected by the B4 gate.
        when(availabilityPort.hasExactAvailableSlot(providerId, startsAt, endsAt)).thenReturn(true);
        when(effectivePricePort.calculateBookingTotalCents(listingId, 5000L, startsAt, endsAt))
                .thenReturn(17_300L);
        when(bookingRepository.save(any(Booking.class))).thenAnswer(inv -> inv.getArgument(0));

        Booking booking = service.create(consumerId, listingId, startsAt, endsAt, "weekend stay");

        assertEquals(17_300L, booking.getPriceCents());
        verify(effectivePricePort).calculateBookingTotalCents(listingId, 5000L, startsAt, endsAt);
    }

    @Test
    void create_rejectsWindowThatDoesNotMatchAnExactSlot() {
        // codex-review-fixes-plan B4 (Option M): isAvailable is an overlap
        // check; the booking must match an open slot exactly. A sub-window that
        // is "available" still must not pass create — it would only fail at
        // confirm's bookSlot. Fail early with BadRequestException (400).
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        UUID listingId = Instancio.create(UUID.class);
        Instant now = Instant.now();

        when(listingPriceProvider.getListingInfo(listingId))
                .thenReturn(new ListingInfo(providerId, 5000L));
        when(availabilityPort.isAvailable(providerId, now, now.plusSeconds(3600))).thenReturn(true);
        when(availabilityPort.hasExactAvailableSlot(providerId, now, now.plusSeconds(3600))).thenReturn(false);

        assertThrows(BadRequestException.class,
                () -> service.create(consumerId, listingId, now, now.plusSeconds(3600), "test notes"));
        verify(bookingRepository, never()).save(any(Booking.class));
    }

    @Test
    void confirm_changesStatusFromPendingToConfirmed() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        Booking confirmed = service.confirm(id, authentication);

        assertEquals(BookingStatus.CONFIRMED, confirmed.getStatus());
    }

    @Test
    void complete_changesStatusFromConfirmedToCompleted() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        booking.confirm();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        // F-003: the settled payment fact — the completion gate's open door.
        when(paymentIntentLookupPort.isBookingPayableSettled(id)).thenReturn(true);

        Booking completed = service.complete(id, authentication);

        assertEquals(BookingStatus.COMPLETED, completed.getStatus());
    }

    @Test
    void complete_refusesBeforeThePaymentIsSettled() {
        // F-003: the provider's bare word is not payment — a confirmed
        // booking whose money never landed must not reach the terminal
        // COMPLETED state (the consumer would walk away with a rendered
        // stay and no capture). The refusal is total: no state move, no
        // cache invalidation, the booking stays CONFIRMED.
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        booking.confirm();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(paymentIntentLookupPort.isBookingPayableSettled(id)).thenReturn(false);

        assertThrows(ConflictException.class, () -> service.complete(id, authentication));

        assertEquals(BookingStatus.CONFIRMED, booking.getStatus());
        // F-003 round-1 follow-up (CodeRabbit, the verify-overload Minor):
        // verifyNoInteractions covers BOTH publishEvent overloads — the old
        // "never().publishEvent(any())" compiled against the ApplicationEvent
        // overload while the registry publishes CacheInvalidationRequested
        // through the Object one, so it could never catch the regression it
        // existed to catch.
        verifyNoInteractions(eventPublisher);
    }

    @Test
    void complete_completesAZeroPricedBookingWithoutASettledPayment() {
        // F-003 round-1 follow-up (CodeRabbit, the zero-priced Minor): a
        // zero-priced booking owes no money — the payment_intents table
        // requires amount_cents > 0, so a settled intent CANNOT exist for it;
        // the honest lookup answer is false and the gate must not pin the
        // stay behind a permanent 409. The pricing path stores the zero
        // total on the booking (a fully discounted calendar window), so
        // the exemption is load-bearing for real rows, not a hypothetical.
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 0L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        booking.confirm();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        // The honest answer for a zero-priced booking: no intent can exist.
        when(paymentIntentLookupPort.isBookingPayableSettled(id)).thenReturn(false);

        Booking completed = service.complete(id, authentication);

        assertEquals(BookingStatus.COMPLETED, completed.getStatus());
    }

    @Test
    void cancel_changesStatusToCancelled() {
        UUID id = Instancio.create(UUID.class);
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getConsumerId), consumerId)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        Booking cancelled = service.cancel(id, authentication);

        assertEquals(BookingStatus.CANCELLED, cancelled.getStatus());
    }

    @Test
    void getById_throwsResourceNotFoundException() {
        UUID id = Instancio.create(UUID.class);
        when(bookingRepository.findById(id)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> service.getById(id));
    }

    @Test
    void confirm_throwsWhenNotProvider() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(Instancio.create(UUID.class));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.confirm(id, authentication));
    }

    @Test
    void cancel_throwsWhenNotParticipant() {
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(Instancio.create(UUID.class));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        assertThrows(AccessDeniedException.class, () -> service.cancel(id, authentication));
    }

    @Test
    void getByIdForUser_success() {
        UUID id = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getId), id)
                .set(field(Booking::getConsumerId), userId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(userId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        Booking result = service.getByIdForUser(id, authentication);

        assertNotNull(result);
        assertEquals(id, result.getId());
    }

    @Test
    void getByIdForUser_throwsNotFoundWhenNotParticipant_a03PublishedContract() {
        // A-03 (compliance plan 0.6 — the measured 404/403 contract defect):
        // the endpoint's published OpenAPI contract reads "the consumer or
        // the provider of the booking (or ADMIN); anyone else gets 404" — an
        // authenticated non-participant must not learn the booking exists.
        // The previous assertion here pinned the DEFECT (AccessDeniedException
        // = a 403 existence leak); it now pins the published privacy sentence.
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(Instancio.create(UUID.class));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class,
                () -> service.getByIdForUser(id, authentication));
        assertEquals("Booking not found: " + id, ex.getMessage());
    }

    @Test
    void getByIdForUser_allowsTheProviderParticipant_a03() {
        UUID id = UUID.randomUUID();
        UUID providerId = UUID.randomUUID();
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getId), id)
                .set(field(Booking::getConsumerId), Instancio.create(UUID.class))
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        Booking result = service.getByIdForUser(id, authentication);

        assertEquals(id, result.getId());
    }

    @Test
    void getByIdForUser_allowsTheAdminBypass_a03() {
        UUID id = UUID.randomUUID();
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getId), id)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(Instancio.create(UUID.class));
        when(currentUserProvider.isAdmin(authentication)).thenReturn(true);

        Booking result = service.getByIdForUser(id, authentication);

        assertEquals(id, result.getId());
    }

    @Test
    void listByConsumer_returnsBookings() {
        UUID consumerId = Instancio.create(UUID.class);
        Pageable pageable = Pageable.unpaged();
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(bookingRepository.findByConsumerId(consumerId, pageable))
                .thenReturn(Page.empty());

        var result = service.listByConsumer(consumerId, pageable, authentication);

        assertNotNull(result);
    }

    @Test
    void listByProvider_returnsBookings() {
        UUID providerId = Instancio.create(UUID.class);
        Pageable pageable = Pageable.unpaged();
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);
        when(bookingRepository.findByProviderId(providerId, pageable))
                .thenReturn(Page.empty());

        var result = service.listByProvider(providerId, pageable, authentication);

        assertNotNull(result);
    }

    @Test
    void listByStatus_returnsBookings() {
        Pageable pageable = Pageable.unpaged();
        when(bookingRepository.findByStatus(BookingStatus.PENDING, pageable))
                .thenReturn(Page.empty());

        var result = service.listByStatus(BookingStatus.PENDING, pageable);

        assertNotNull(result);
    }

    @Test
    void listAll_returnsBookings() {
        Pageable pageable = Pageable.unpaged();
        when(bookingRepository.findAll(pageable)).thenReturn(Page.empty());

        var result = service.listAll(pageable);

        assertNotNull(result);
    }

    @Test
    void listAllSummaries_returnsSummaries() {
        Pageable pageable = Pageable.unpaged();
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findAll(pageable))
                .thenReturn(new PageImpl<>(List.of(booking)));

        var result = service.listAllSummaries(pageable);

        assertNotNull(result);
        assertEquals(1, result.getTotalElements());
    }

    @Test
    void autoCancel_cancelsPendingBooking() {
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoCancel(id);

        assertEquals(BookingStatus.CANCELLED, booking.getStatus());
    }

    @Test
    void autoCancel_alreadyCancelled_doesNothing() {
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.CANCELLED)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoCancel(id);

        assertEquals(BookingStatus.CANCELLED, booking.getStatus());
    }

    @Test
    void autoConfirm_confirmsPendingBooking() {
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoConfirm(id);

        assertEquals(BookingStatus.CONFIRMED, booking.getStatus());
    }

    @Test
    void autoConfirm_alreadyConfirmed_doesNothing() {
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.CONFIRMED)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoConfirm(id);

        assertEquals(BookingStatus.CONFIRMED, booking.getStatus());
    }

    @Test
    void autoConfirm_cancelledBooking_doesNothing_neverThrows() {
        // CodeRabbit review round on #741's part 4 (2026-10-28, Minor —
        // Stability & Availability): a COMPLETED payment event arriving for
        // a CANCELLED booking must stay a no-op — the pre-fix guard ignored
        // CONFIRMED alone, so booking.confirm() answered
        // ConflictException and the event publication registry resubmitted
        // the undeliverable transition forever.
        UUID id = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.CANCELLED)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoConfirm(id);

        assertEquals(BookingStatus.CANCELLED, booking.getStatus());
    }

    @Test
    void listByStatusSummary_withString_returnsSummaries() {
        Pageable pageable = Pageable.unpaged();
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findByStatus(BookingStatus.PENDING, pageable))
                .thenReturn(new PageImpl<>(List.of(booking)));

        var result = service.listByStatusSummary("PENDING", pageable);

        assertNotNull(result);
        assertEquals(1, result.getTotalElements());
    }

    @Test
    void listByStatusSummary_withInvalidString_throws() {
        Pageable pageable = Pageable.unpaged();

        assertThrows(com.marketplace.shared.api.BadRequestException.class,
                () -> service.listByStatusSummary("INVALID", pageable));
    }

    // ==================== R2: the ownership argument at every call site ====================

    /**
     * R2 (comprehensive-review-ar-fix plan §4/R2): every slot write carries
     * the acting booking's own id — the ownership contract that makes a
     * non-owner release a no-op at the availability module. One test per
     * call site (confirm, cancel, autoConfirm, autoCancel); each constructs
     * a booking with a REAL window so the port branch actually executes,
     * then asserts the exact argument tuple.
     */
    private Booking pendingBookingWithWindow(UUID providerId, UUID consumerId, Instant startsAt, Instant endsAt) {
        return Instancio.of(Booking.class)
                .set(field(Booking::getConsumerId), consumerId)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), startsAt)
                .set(field(Booking::getEndsAt), endsAt)
                .create();
    }

    @Test
    void confirm_booksSlotInTheBookingName_r2() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Instant startsAt = Instant.now();
        Instant endsAt = startsAt.plusSeconds(3600);
        Booking booking = pendingBookingWithWindow(providerId, Instancio.create(UUID.class), startsAt, endsAt);
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        service.confirm(id, authentication);

        verify(availabilityPort).bookSlot(providerId, startsAt, endsAt, booking.getId());
    }

    @Test
    void cancel_releasesSlotInTheBookingName_r2() {
        UUID id = Instancio.create(UUID.class);
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Instant startsAt = Instant.now();
        Instant endsAt = startsAt.plusSeconds(3600);
        Booking booking = pendingBookingWithWindow(providerId, consumerId, startsAt, endsAt);
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(consumerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        service.cancel(id, authentication);

        verify(availabilityPort).releaseSlot(providerId, startsAt, endsAt, booking.getId(), null);
    }

    @Test
    void autoConfirm_booksSlotInTheBookingName_r2() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Instant startsAt = Instant.now();
        Instant endsAt = startsAt.plusSeconds(3600);
        Booking booking = pendingBookingWithWindow(providerId, Instancio.create(UUID.class), startsAt, endsAt);
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoConfirm(id);

        verify(availabilityPort).bookSlot(providerId, startsAt, endsAt, booking.getId());
    }

    @Test
    void autoCancel_releasesSlotInTheBookingName_r2() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Instant startsAt = Instant.now();
        Instant endsAt = startsAt.plusSeconds(3600);
        Booking booking = pendingBookingWithWindow(providerId, Instancio.create(UUID.class), startsAt, endsAt);
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoCancel(id);

        verify(availabilityPort).releaseSlot(providerId, startsAt, endsAt, booking.getId(), null);
    }

    // ------------------------------------------------------------------
    // A-03 (compliance plan 0.6 — the BookingConfirmedEvent publication,
    // the unit-level half of the PublishedEvents gate; the module-level
    // half rides CI via BookingModuleIntegrationTest).
    // ------------------------------------------------------------------

    @Test
    void confirm_publishesBookingConfirmedEvent_a03() {
        UUID id = Instancio.create(UUID.class);
        UUID consumerId = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getId), id)
                .set(field(Booking::getConsumerId), consumerId)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));
        when(currentUserProvider.getCurrentUserId(authentication)).thenReturn(providerId);
        when(currentUserProvider.isAdmin(authentication)).thenReturn(false);

        service.confirm(id, authentication);

        verify(eventPublisher).publishEvent(new BookingConfirmedEvent(id));
    }

    @Test
    void autoConfirm_publishesBookingConfirmedEvent_a03() {
        UUID id = Instancio.create(UUID.class);
        UUID providerId = Instancio.create(UUID.class);
        Booking booking = Instancio.of(Booking.class)
                .set(field(Booking::getId), id)
                .set(field(Booking::getProviderId), providerId)
                .set(field(Booking::getPriceCents), 5000L)
                .set(field(Booking::getNotes), "notes")
                .set(field(Booking::getStatus), BookingStatus.PENDING)
                .set(field(Booking::getStartsAt), null)
                .set(field(Booking::getEndsAt), null)
                .create();
        when(bookingRepository.findById(id)).thenReturn(Optional.of(booking));

        service.autoConfirm(id);

        verify(eventPublisher).publishEvent(new BookingConfirmedEvent(id));
    }
}
