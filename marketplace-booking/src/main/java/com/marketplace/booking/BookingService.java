package com.marketplace.booking;

import com.marketplace.booking.spi.BookingSpi;
import com.marketplace.shared.api.AvailabilityPort;
import com.marketplace.shared.api.BookingSummary;
import com.marketplace.shared.api.BookingCancelledEvent;
import com.marketplace.shared.api.BookingConfirmedEvent;
import com.marketplace.shared.api.BookingCreatedEvent;
import com.marketplace.shared.api.CacheInvalidationRequested;
import com.marketplace.shared.api.EffectivePricePort;
import com.marketplace.shared.api.ListingPriceProvider;
import com.marketplace.shared.api.ListingPriceProvider.ListingInfo;
import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.PaymentIntentLookupPort;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.security.CurrentUserProvider;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.resilience.annotation.ConcurrencyLimit;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import io.micrometer.observation.annotation.Observed;

import java.time.Instant;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
public class BookingService implements BookingSpi {

    private final BookingRepository bookingRepository;
    private final CurrentUserProvider currentUserProvider;
    private final ApplicationEventPublisher eventPublisher;
    private final ListingPriceProvider listingPriceProvider;
    private final AvailabilityPort availabilityPort;
    private final EffectivePricePort effectivePricePort;
    private final PaymentIntentLookupPort paymentIntentLookupPort;
    private final org.springframework.jdbc.core.JdbcTemplate jdbcTemplate;

    /**
     * Row 14 (agent findings 2026-10-26 14:33 export, CWE-362): the
     * per-WINDOW cancellation lock — the serialization point the legacy
     * duplicate-claimant transfer needed. Cancellation, survivor
     * selection, and the hold transfer run as ONE critical section per
     * exact slot window: the advisory transaction lock (the house
     * {@code saved-search-scan:}/{@code ai-knowledge-source:} pattern —
     * domain-separated key string, {@code hashtextextended}, released
     * automatically at the surrounding transaction's commit or rollback,
     * no unlock path to forget). A concurrent cancellation of a sibling
     * claimant of the SAME window waits here, then reads the first
     * canceller's COMMITTED state (the cancelled status, the transferred
     * hold) and re-derives its own survivor from the truth — the
     * pre-fix race could mark the slot reserved by a booking whose own
     * cancellation was already in flight. Every cancellation path (cancel
     * and autoCancel) acquires the SAME key in the SAME order, before any
     * survivor read.
     */
    static final String WINDOW_CANCEL_LOCK =
            "SELECT pg_advisory_xact_lock(hashtextextended("
                    + "'booking-window-cancel:' || ?::text || ':' || ?::text || ':' || ?::text, 0))";

    public BookingService(BookingRepository bookingRepository,
                          CurrentUserProvider currentUserProvider,
                          ApplicationEventPublisher eventPublisher,
                          ListingPriceProvider listingPriceProvider,
                          AvailabilityPort availabilityPort,
                          EffectivePricePort effectivePricePort,
                          PaymentIntentLookupPort paymentIntentLookupPort,
                          org.springframework.jdbc.core.JdbcTemplate jdbcTemplate) {
        this.bookingRepository = bookingRepository;
        this.currentUserProvider = currentUserProvider;
        this.eventPublisher = eventPublisher;
        this.listingPriceProvider = listingPriceProvider;
        this.availabilityPort = availabilityPort;
        this.effectivePricePort = effectivePricePort;
        this.paymentIntentLookupPort = paymentIntentLookupPort;
        this.jdbcTemplate = jdbcTemplate;
    }

    /** Row 14: the window's cancel critical section begins — see {@link #WINDOW_CANCEL_LOCK}. */
    private void lockWindowCancellation(UUID providerId, java.time.Instant startsAt, java.time.Instant endsAt) {
        jdbcTemplate.queryForList(WINDOW_CANCEL_LOCK, Object.class,
                providerId.toString(), startsAt.toString(), endsAt.toString());
    }

    @Transactional(readOnly = true)
    @Cacheable("bookings")
    public Booking getById(UUID id) {
        return bookingRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Booking", id));
    }

    @Transactional(readOnly = true)
    public Booking getByIdForUser(UUID id, Authentication authentication) {
        Booking booking = getById(id);
        // A-03 (compliance plan 0.6 — the measured 404/403 contract defect):
        // the endpoint's published contract (the OpenAPI operation document,
        // the mobile developer's contract) reads "the consumer or the provider
        // of the booking (or ADMIN); anyone else gets 404" — but the measured
        // behavior answered 403 to an authenticated non-participant, leaking
        // the booking's existence. The privacy sentence wins because it is the
        // published promise (error taxonomy NOT_FOUND through the official
        // ErrorResponseException carrier), and it matches the house precedent
        // for private two-party artifacts (L51's group leave: "an honest 404
        // for both the missing group and the non-member"). The write paths
        // (cancel) keep the ownership 403 — their published contracts make no
        // 404 promise, and a 403 there is the documented ownership gate.
        if (!isParticipantOrAdmin(booking, authentication)) {
            throw new ResourceNotFoundException("Booking", id);
        }
        return booking;
    }

    @Transactional(readOnly = true)
    public Page<Booking> listByConsumer(UUID consumerId, Pageable pageable, Authentication authentication) {
        verifyUserOrAdmin(consumerId, authentication);
        return bookingRepository.findByConsumerId(consumerId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<Booking> listByProvider(UUID providerId, Pageable pageable, Authentication authentication) {
        verifyUserOrAdmin(providerId, authentication);
        return bookingRepository.findByProviderId(providerId, pageable);
    }

    @Transactional(readOnly = true)
    public Page<Booking> listByStatus(BookingStatus status, Pageable pageable) {
        return bookingRepository.findByStatus(status, pageable);
    }

    @Transactional(readOnly = true)
    public Page<Booking> listAll(Pageable pageable) {
        return bookingRepository.findAll(pageable);
    }

    @Transactional(readOnly = true)
    public Page<BookingSummary> listAllSummaries(Pageable pageable) {
        return listAll(pageable).map(this::toBookingSummary);
    }

    @Transactional(readOnly = true)
    public Page<BookingSummary> listByStatusSummary(BookingStatus status, Pageable pageable) {
        return listByStatus(status, pageable).map(this::toBookingSummary);
    }

    /**
     * Accepts a status string from the admin API, parses it to BookingStatus,
     * and returns a page of BookingSummary. Wraps BadRequestException
     * to prevent leaking internal enum/package details.
     */
    @Transactional(readOnly = true)
    public Page<BookingSummary> listByStatusSummary(String status, Pageable pageable) {
        try {
            // Locale.ROOT: enum names are ASCII protocol keys — the
            // default-locale toUpperCase() turns "confirmed" into
            // "CONFİRMED" (U+0130) under a Turkish JVM locale and
            // valueOf rejects it (JDK String.toUpperCase @apiNote
            // prescribes toUpperCase(Locale.ROOT); same rule as
            // Currencies.normalize / CurrencyExchangeProperties).
            BookingStatus bookingStatus = BookingStatus.valueOf(status.toUpperCase(Locale.ROOT));
            return listByStatusSummary(bookingStatus, pageable);
        } catch (IllegalArgumentException e) {
            throw new BadRequestException("Invalid booking status: " + status);
        }
    }

    @Observed(name = "booking.create")
    @PreAuthorize("hasRole('CONSUMER')")
    public Booking create(UUID consumerId, UUID listingId, Instant startsAt, Instant endsAt, String notes) {
        ListingInfo info = listingPriceProvider.getListingInfo(listingId);
        // CodeRabbit review round on #741's part 4 (2026-10-28, Major —
        // Functional Correctness): the create path's own eligibility gate.
        // The claim edge (bookSlot) guarded only the confirm surface — a
        // suspended provider with a previously-open slot accepted a PENDING
        // booking that confirm could then only answer with a 409. The
        // port's requireEligibleProvider is the SAME authority the claim
        // edge applies (row 11's policy: only a VERIFIED profile receives
        // bookable demand); the slot facts below stay pure slot facts.
        availabilityPort.requireEligibleProvider(info.providerId());
        if (!availabilityPort.isAvailable(info.providerId(), startsAt, endsAt)) {
            throw new BadRequestException("The provider is not available at the requested time");
        }
        if (!availabilityPort.hasExactAvailableSlot(info.providerId(), startsAt, endsAt)) {
            // codex-review-fixes-plan B4 (Option M): isAvailable() is an overlap
            // check (search semantics); bookSlot() needs an exact open slot. A
            // sub-window would pass create and only fail at confirm — reject it
            // here with an early 400 instead. The gate runs BEFORE the L26
            // effective-price computation (fail fast — no pricing for a window
            // confirm could never book).
            throw new BadRequestException("The requested time window must match an available slot exactly");
        }
        // L26 (feature-expansion roadmap §5): the booking total is the EFFECTIVE
        // price of the stay window, derived through the pricing module's
        // EffectivePricePort (the roadmap's change contract: BookingService
        // derives the total via the day-sliced [startsAt, endsAt) pricing instead
        // of the static listing price). For a listing with no calendar rows the
        // port answers the flat base price — the pre-L26 number, byte-identical
        // (the roadmap's most important criterion, backward compatibility).
        long totalCents = effectivePricePort.calculateBookingTotalCents(
                listingId, info.priceCents(), startsAt, endsAt);
        Booking booking = Booking.create(consumerId, info.providerId(), listingId, totalCents,
                info.currency(), startsAt, endsAt, notes);
        Booking saved = bookingRepository.save(booking);
        eventPublisher.publishEvent(new BookingCreatedEvent(saved.getId()));
        return saved;
    }

    @Observed(name = "booking.confirm")
    @PreAuthorize("hasAnyRole('PROVIDER','ADMIN')")
    @Retry(name = "booking")
    @ConcurrencyLimit(10)
    public Booking confirm(UUID id, Authentication authentication) {
        Booking booking = getById(id);
        verifyProviderOwnership(booking, authentication);
        booking.confirm();
        if (booking.getStartsAt() != null && booking.getEndsAt() != null) {
            // R2: the booking books the slot in its own name — the ownership
            // claim that makes a later non-owner release a no-op.
            availabilityPort.bookSlot(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt(), booking.getId());
        }
        eventPublisher.publishEvent(new BookingConfirmedEvent(booking.getId()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("bookings"), id));
        return booking;
    }

    @Observed(name = "booking.complete")
    @PreAuthorize("hasAnyRole('PROVIDER','ADMIN')")
    @Retry(name = "booking")
    @ConcurrencyLimit(10)
    public Booking complete(UUID id, Authentication authentication) {
        Booking booking = getById(id);
        verifyProviderOwnership(booking, authentication);
        // F-003 (adversarial review 2026-12-01): the provider's bare word is
        // not payment — completion is the service-rendered terminal state,
        // and the money must have landed at least once BEFORE it is written.
        // The old edge let a confirmed-but-unpaid booking reach COMPLETED
        // (the consumer then walked away with a rendered stay and no
        // capture); the settled family is the payments module's own
        // "money landed" vocabulary, so a partially-refunded stay (a
        // disputed discount) still completes honestly. The refusal is
        // total: no state move, no event, before the write.
        //
        // F-003 round-1 follow-up (CodeRabbit, the zero-priced Minor): a
        // ZERO-priced booking owes no money — the payment_intents table
        // requires amount_cents > 0 (a zero-total intent cannot exist by
        // design), so gating it on a settled payment would pin the stay
        // behind a permanent 409 with no completion path at all. The gate
        // applies exactly where there is money to capture — the same
        // zero-total exemption the F-001 orders twin already carries.
        Long priceCents = booking.getPriceCents();
        boolean moneyToCapture = priceCents != null && priceCents > 0;
        if (moneyToCapture && !paymentIntentLookupPort.isBookingPayableSettled(id)) {
            throw new ConflictException("Booking " + id
                    + " cannot be completed before its payment is captured");
        }
        booking.complete();
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("bookings"), id));
        return booking;
    }

    @Observed(name = "booking.cancel")
    // CodeRabbit #4209499463 (adopted from the root): ADMIN joins the role
    // gate — the controller's published contract promises "participant (or
    // ADMIN) may cancel", and the participant gate below already admits an
    // admin; an ADMIN-only token was rejected at THIS role gate before ever
    // reaching it.
    @PreAuthorize("hasAnyRole('CONSUMER','PROVIDER','ADMIN')")
    @Retry(name = "booking")
    @ConcurrencyLimit(10)
    public Booking cancel(UUID id, Authentication authentication) {
        Booking booking = getById(id);
        verifyParticipantOwnership(booking, authentication);
        booking.cancel();
        if (booking.getStartsAt() != null && booking.getEndsAt() != null) {
            // Row 14: the window's critical section — cancellation, survivor
            // selection, and transfer as one unit (see WINDOW_CANCEL_LOCK).
            lockWindowCancellation(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt());
            // R2: the release carries this booking's id — only the hold this
            // booking placed can be freed (a PENDING sibling's cancel no longer
            // releases a CONFIRMED booking's window) — and the surviving active
            // claimant when one exists (review round on the rebased head: a
            // legacy window can carry older CONFIRMED/COMPLETED claimants
            // alongside the reconciled owner; the owner's cancel TRANSFERS the
            // hold to the survivor instead of reopening the window).
            availabilityPort.releaseSlot(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt(),
                    booking.getId(), survivingActiveClaimant(booking));
        }
        eventPublisher.publishEvent(new BookingCancelledEvent(booking.getId()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("bookings"), id));
        return booking;
    }

    @Observed(name = "booking.auto.cancel")
    public void autoCancel(UUID id) {
        Booking booking = getById(id);
        if (booking.getStatus() == BookingStatus.CANCELLED) {
            return;
        }
        booking.cancel();
        if (booking.getStartsAt() != null && booking.getEndsAt() != null) {
            // Row 14: the SAME critical section on the SAME key in the SAME
            // order — every cancellation path serializes per window.
            lockWindowCancellation(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt());
            // R2: the release carries this booking's id — only the hold this
            // booking placed can be freed (a PENDING sibling's cancel no longer
            // releases a CONFIRMED booking's window) — and the surviving active
            // claimant when one exists (the auto-cancel leg of the same
            // review-round transfer contract).
            availabilityPort.releaseSlot(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt(),
                    booking.getId(), survivingActiveClaimant(booking));
        }
        eventPublisher.publishEvent(new BookingCancelledEvent(booking.getId()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("bookings"), id));
    }

    /**
     * R2 review round (the wave's rebased head): the booking module owns the
     * claimant data, so the release's survivor knowledge is resolved HERE and
     * carried into the availability port call — the most recent non-deleted
     * CONFIRMED/COMPLETED booking on the same exact window other than the one
     * being cancelled, in V73's reconciliation total order (createdAt, id)
     * newest-first. {@code null} when the cancelled booking was the only
     * active claimant (the release then reopens the window). PENDING
     * bookings never claim a window (the claim happens at confirm), so they
     * are not survivors by contract.
     */
    private UUID survivingActiveClaimant(Booking cancelled) {
        return bookingRepository
                .findFirstByProviderIdAndStartsAtAndEndsAtAndStatusInAndIdNotOrderByCreatedAtDescIdDesc(
                        cancelled.getProviderId(), cancelled.getStartsAt(), cancelled.getEndsAt(),
                        java.util.List.of(BookingStatus.CONFIRMED, BookingStatus.COMPLETED),
                        cancelled.getId())
                .map(Booking::getId)
                .orElse(null);
    }

    public void autoConfirm(UUID id) {
        Booking booking = getById(id);
        // CodeRabbit review round on #741's part 4 (2026-10-28, Minor —
        // Stability & Availability): the guard admits PENDING bookings
        // only. The pre-fix shape ignored CONFIRMED alone, so a COMPLETED
        // payment event arriving for a CANCELLED booking reached
        // booking.confirm() and answered ConflictException — the event
        // publication registry then resubmitted the undeliverable
        // transition forever. Every non-PENDING state (CANCELLED,
        // CONFIRMED, COMPLETED, ...) is none of the payment's business
        // anymore; the sibling settlement paths (orders, lending) apply
        // the same non-settleable-state silence.
        if (booking.getStatus() != BookingStatus.PENDING) {
            return;
        }
        booking.confirm();
        if (booking.getStartsAt() != null && booking.getEndsAt() != null) {
            // R2: the booking books the slot in its own name — the ownership
            // claim that makes a later non-owner release a no-op.
            availabilityPort.bookSlot(booking.getProviderId(), booking.getStartsAt(), booking.getEndsAt(), booking.getId());
        }
        eventPublisher.publishEvent(new BookingConfirmedEvent(booking.getId()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("bookings"), id));
    }

    private void verifyProviderOwnership(Booking booking, Authentication authentication) {
        UUID currentUserId = currentUserProvider.getCurrentUserId(authentication);
        if (!booking.getProviderId().equals(currentUserId) && !currentUserProvider.isAdmin(authentication)) {
            throw new AccessDeniedException("You are not the provider for this booking");
        }
    }

    private void verifyParticipantOwnership(Booking booking, Authentication authentication) {
        if (!isParticipantOrAdmin(booking, authentication)) {
            throw new AccessDeniedException("You are not a participant in this booking");
        }
    }

    /**
     * The single participant predicate shared by both booking read/write
     * ownership gates — A-03 extracted it so the 404 (read, the published
     * privacy contract) and the 403 (write, the ownership gate) differ ONLY
     * in the exception they raise, never in who they admit.
     */
    private boolean isParticipantOrAdmin(Booking booking, Authentication authentication) {
        UUID currentUserId = currentUserProvider.getCurrentUserId(authentication);
        return booking.getConsumerId().equals(currentUserId)
                || booking.getProviderId().equals(currentUserId)
                || currentUserProvider.isAdmin(authentication);
    }

    private void verifyUserOrAdmin(UUID userId, Authentication authentication) {
        UUID currentUserId = currentUserProvider.getCurrentUserId(authentication);
        if (!currentUserId.equals(userId) && !currentUserProvider.isAdmin(authentication)) {
            throw new AccessDeniedException("You can only access your own bookings");
        }
    }

    private BookingSummary toBookingSummary(Booking booking) {
        return new BookingSummary(
                booking.getId(),
                booking.getConsumerId(),
                booking.getProviderId(),
                booking.getListingId(),
                booking.getStatus().name(),
                booking.getPriceCents(),
                booking.getCurrency(),
                booking.getStartsAt(),
                booking.getEndsAt(),
                booking.getCreatedAt(),
                booking.getUpdatedAt()
        );
    }
}
