package com.marketplace.payments;

import com.marketplace.payments.spi.PaymentIntentSearch;
import com.marketplace.payments.spi.PaymentsSpi;
import com.marketplace.payments.spi.SettlementEligibilityReport;
import com.marketplace.shared.api.BadRequestException;
import com.marketplace.shared.api.BookingInfo;
import com.marketplace.shared.api.BookingParticipantProvider;
import com.marketplace.shared.api.CacheInvalidationRequested;
import com.marketplace.shared.api.Currencies;
import com.marketplace.shared.api.PaymentStateChangedEvent;
import com.marketplace.shared.api.PaymentSummary;
import com.marketplace.shared.api.ConflictException;
import com.marketplace.shared.api.ResourceNotFoundException;
import com.marketplace.shared.api.ServiceUnavailableException;
import com.marketplace.shared.security.CurrentUserProvider;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.github.resilience4j.retry.annotation.Retry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.resilience.annotation.ConcurrencyLimit;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.validation.annotation.Validated;

import jakarta.validation.constraints.Min;

import io.micrometer.observation.annotation.Observed;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import java.util.UUID;

@Service
@Transactional
@Validated
public class PaymentsService implements PaymentsSpi {

    private static final Logger log = LoggerFactory.getLogger(PaymentsService.class);

    private final PaymentIntentRepository paymentIntentRepository;
    private final PaymentRepository paymentRepository;
    private final PaymentWebhookEventRepository webhookEventRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final CurrentUserProvider currentUserProvider;
    private final BookingParticipantProvider bookingParticipantProvider;
    private final PaymentWebhookSecurity paymentWebhookSecurity;
    private final WebhookEventRecorder webhookEventRecorder;
    private final PaymentIntentSettlementService paymentIntentSettlementService;
    private final SettlementEligibilityService settlementEligibilityService;
    private final ObjectProvider<PspChannel> pspChannel;
    private final CommissionProperties commissionProperties;
    private final PaymentRefundOperationJournal refundOperationJournal;

    public PaymentsService(PaymentIntentRepository paymentIntentRepository,
                           PaymentRepository paymentRepository,
                           PaymentWebhookEventRepository webhookEventRepository,
                           ApplicationEventPublisher eventPublisher,
                           CurrentUserProvider currentUserProvider,
                           BookingParticipantProvider bookingParticipantProvider,
                           PaymentWebhookSecurity paymentWebhookSecurity,
                           WebhookEventRecorder webhookEventRecorder,
                           PaymentIntentSettlementService paymentIntentSettlementService,
                           SettlementEligibilityService settlementEligibilityService,
                           ObjectProvider<PspChannel> pspChannel,
                           CommissionProperties commissionProperties,
                           PaymentRefundOperationJournal refundOperationJournal) {
        this.paymentIntentRepository = paymentIntentRepository;
        this.paymentRepository = paymentRepository;
        this.webhookEventRepository = webhookEventRepository;
        this.eventPublisher = eventPublisher;
        this.currentUserProvider = currentUserProvider;
        this.bookingParticipantProvider = bookingParticipantProvider;
        this.paymentWebhookSecurity = paymentWebhookSecurity;
        this.webhookEventRecorder = webhookEventRecorder;
        this.paymentIntentSettlementService = paymentIntentSettlementService;
        this.settlementEligibilityService = settlementEligibilityService;
        this.pspChannel = pspChannel;
        this.commissionProperties = commissionProperties;
        this.refundOperationJournal = refundOperationJournal;
    }

    public boolean processWebhookEvent(String provider, String eventId, String eventType, String signature) {
        return processWebhookEvent(provider, eventId, eventType, signature, null, null);
    }

    public boolean processWebhookEvent(String provider, String eventId, String eventType, String signature,
                                       UUID paymentIntentId, String externalId) {
        // D-009: every dispatch-relevant field rides inside the MAC — a
        // captured signature can no longer be re-pointed at another
        // provider (the dedup key's left half) or another payment intent
        // (the confirmIntent target on this internal path).
        paymentWebhookSecurity.validateSignature(provider, eventId, eventType, paymentIntentId, externalId, signature);
        return handleVerifiedWebhook(provider, eventId, eventType, paymentIntentId, externalId);
    }

    /**
     * Provider-verified webhook dispatch: the signature was verified by the
     * channel itself (Stripe: SDK constructEvent with DEFAULT_TOLERANCE), so
     * only deduplication and dispatch remain. The event row is inserted and
     * committed FIRST (in its own transaction, {@link WebhookEventRecorder})
     * — the unique (provider, event_id) index is the serialization point, so a
     * concurrent delivery of the same event loses cleanly here and is answered
     * as already-processed instead of failing later with a 5xx (CodeRabbit
     * #241, B5 provider-scoped). A dispatch that fails rolls this transaction
     * back AND removes the committed row, so the provider's retry re-processes
     * the event instead of hitting the dedup gate forever.
     */
    boolean handleVerifiedWebhook(String provider, String eventId, String eventType,
                                  UUID paymentIntentId, String externalId) {
        return handleVerifiedWebhook(provider, eventId, eventType, paymentIntentId, externalId, null, null);
    }

    /**
     * Full verified dispatch (L19): the Stripe route forwards the refund
     * snapshot extracted from {@code charge.refunded} payloads; the legacy
     * HMAC route has no payload and passes none.
     */
    boolean handleVerifiedWebhook(String provider, String eventId, String eventType,
                                  UUID paymentIntentId, String externalId,
                                  PspChannel.RefundSnapshot refund) {
        return handleVerifiedWebhook(provider, eventId, eventType, paymentIntentId, externalId, refund, null);
    }

    /**
     * R10 (Wave 2) — the verified dispatch against the durable inbox: the
     * recorder commits the row (RECEIVED, full re-delivery contract, raw
     * payload) in its own transaction FIRST, the dispatch runs, and the row's
     * terminal state follows the dispatch's own transaction discipline — the
     * settlement events are marked SETTLED inside the settlement transaction
     * (atomic with the money), the rest are marked by the idempotent backstop
     * below. The measured defect this closes: a worker stop between the
     * recorder's commit and the dispatch's completion used to strand the dedup
     * row forever (the provider's retries answered already-processed against
     * a tombstone) — the money transition was lost permanently. Now the
     * stranded row stays RECEIVED and the recovery sweep re-delivers it.
     *
     * <p>Failure families keep their documented semantics: a dispatch that
     * throws while the worker is alive still triggers the compensating delete
     * (the provider retry re-processes — byte-compatible with the pre-R10
     * contract); the backstop mark sits OUTSIDE that catch so a mark failure
     * after a clean settlement can never delete the row of an event whose
     * settlement already committed (the row would simply stay RECEIVED and be
     * recovered — re-delivery completes as the settlement's own idempotent
     * no-op).</p>
     */
    boolean handleVerifiedWebhook(String provider, String eventId, String eventType,
                                  UUID paymentIntentId, String externalId,
                                  PspChannel.RefundSnapshot refund, String rawPayload) {
        if (webhookEventRepository.findByProviderAndEventId(provider, eventId).isPresent()) {
            return false;
        }
        try {
            webhookEventRecorder.record(provider, eventId, eventType, rawPayload,
                    paymentIntentId, externalId,
                    refund != null ? refund.refundedAmountCents() : null);
        } catch (DataIntegrityViolationException ex) {
            // Distinguish a lost concurrent-duplicate race from every OTHER
            // integrity failure (CodeRabbit #242 round 2: e.g. an oversized
            // provider/eventId/eventType on the legacy route makes the insert
            // fail on column limits — that is NOT "already processed", and
            // acknowledging it with 200 would swallow the event). Only a row
            // that actually exists under this provider+eventId is the
            // concurrent duplicate; anything else must surface.
            if (webhookEventRepository.findByProviderAndEventId(provider, eventId).isEmpty()) {
                throw ex;
            }
            log.info("Webhook event {} concurrently recorded by another delivery — answering already-processed: {}",
                    eventId, ex.getMostSpecificCause().getMessage());
            return false;
        }
        try {
            dispatchWebhookEvent(eventType, paymentIntentId, externalId, refund,
                    new WebhookEventRef(provider, eventId));
        } catch (RuntimeException ex) {
            // The row is committed but the event was NOT processed: remove it
            // so the provider retry re-processes instead of being deduplicated
            // against a tombstone (recorded-and-lost).
            try {
                webhookEventRecorder.delete(provider, eventId);
            } catch (RuntimeException cleanupEx) {
                // Never mask the ORIGINAL dispatch failure — but the surviving
                // RECEIVED row is no longer an operator action: the recovery
                // sweep re-delivers it automatically (R10).
                log.error("Webhook event {} dispatch failed AND the compensating delete failed — the inbox row"
                        + " survives as RECEIVED and the recovery sweep will re-deliver it. Cleanup failure:",
                        eventId, cleanupEx);
            }
            throw ex;
        }
        // R10 backstop — idempotent: the settlement types were already marked
        // inside the settlement's own transaction; the non-settlement types
        // (charge.refunded sync, log-only) are marked here in the carrier's
        // transaction, atomic with their dispatch effects.
        webhookEventRecorder.markSettled(provider, eventId);
        return true;
    }

    /**
     * Stripe webhook entry point: verifies the notification with the
     * provider's own signature scheme, resolves the local intent via the
     * psp_intent_id link (V33) — metadata as the documented cross-check —
     * and runs the verified dispatch. The 503 SU-001 inert answer mirrors
     * the MAIL / MEDIA_S3 provider gates when the channel is unbound.
     */
    @Observed(name = "payment.psp.webhook")
    public boolean handleStripeWebhook(String rawPayload, String signatureHeader) {
        PspChannel channel = requireChannel();
        PspChannel.VerifiedWebhook verified = channel.verifyWebhook(rawPayload, signatureHeader);
        // Verify the signed event first, then acknowledge an already-recorded
        // event before any optional provider API reads. The unique
        // (provider,event_id) insert below remains the concurrent serialization point.
        if (webhookEventRepository.findByProviderAndEventId("stripe", verified.eventId()).isPresent()) {
            return false;
        }
        PspChannel.VerifiedWebhook enriched =
                channel.resolveWebhookDetails(rawPayload, signatureHeader, verified);
        if (enriched != null) {
            verified = enriched; // allows test doubles and no-enrichment channels.
        }
        UUID intentId = verified.marketplaceIntentId();
        if (intentId == null && verified.pspIntentId() != null) {
            intentId = paymentIntentRepository.findByPspIntentId(verified.pspIntentId())
                    .map(PaymentIntent::getId)
                    .orElse(null);
        }
        if (intentId == null && "payment_intent.succeeded".equals(verified.eventType())) {
            // Reject BEFORE recording: a recorded-but-unresolved event is
            // deduplicated forever while never having confirmed the intent —
            // the provider would keep answering 202 for a lost transition
            // (CodeRabbit #241). A non-2xx answer makes Stripe retry, and by
            // the next delivery the intent exists and resolves through the
            // metadata path or the V33 psp_intent_id link.
            throw new ConflictException(
                    "payment_intent.succeeded event " + verified.eventId()
                            + " could not be resolved to a marketplace payment intent —"
                            + " rejecting so the provider retries it");
        }
        return handleVerifiedWebhook("stripe", verified.eventId(), verified.eventType(),
                intentId, verified.pspIntentId(), verified.refund(), rawPayload);
    }

    /**
     * Verified dispatch with the optional refund snapshot extracted from
     * {@code charge.refunded} notifications (L19).
     */
    void dispatchWebhookEvent(String eventType, UUID paymentIntentId, String externalId,
                              PspChannel.RefundSnapshot refund) {
        dispatchWebhookEvent(eventType, paymentIntentId, externalId, refund, null);
    }

    /**
     * R10 (Wave 2) — the recovery sweep's re-delivery entry point: dispatches
     * a recorded inbox row through the SAME verified-dispatch contract the
     * original delivery used (signature verification already happened at
     * record time — the row exists because the notification was verified,
     * so the re-delivery must not re-verify anything).
     *
     * <p><b>Why this is public when {@link #dispatchWebhookEvent} stays
     * package-private:</b> the recovery component calls it through the Spring
     * proxy, and the documented proxying rule (Reference › AOP › Proxying
     * Mechanisms — the N2 lesson this module already carries) is that
     * non-public methods are not reliably advised; the webhook routes reach
     * the package-private form through self-invocation inside this class,
     * the recovery sweep reaches this public form from its own bean. The
     * caller is always inside the payments module — the module boundary is
     * Modulith's, not this method's.</p>
     */
    public void redeliverWebhookEvent(String provider, String eventId, String eventType,
                                      UUID paymentIntentId, String externalId, Long refundAmountCents) {
        PspChannel.RefundSnapshot refund =
                refundAmountCents != null ? new PspChannel.RefundSnapshot(refundAmountCents) : null;
        dispatchWebhookEvent(eventType, paymentIntentId, externalId, refund,
                new WebhookEventRef(provider, eventId));
    }

    /**
     * R10 (Wave 2) — the dispatch carrying its inbox row: the settlement
     * events hand the row to {@link PaymentIntentSettlementService} so the
     * SETTLED mark commits atomically with the money; the other event types
     * leave the marking to the caller's idempotent backstop.
     */
    void dispatchWebhookEvent(String eventType, UUID paymentIntentId, String externalId,
                              PspChannel.RefundSnapshot refund, WebhookEventRef inboxRow) {
        switch (eventType) {
            case "payment_intent.succeeded" -> {
                if (paymentIntentId != null) {
                    log.info("Webhook dispatch: payment_intent.succeeded for intent {}", paymentIntentId);
                    paymentIntentSettlementService.confirm(paymentIntentId, externalId, inboxRow);
                } else {
                    log.warn("Webhook payment_intent.succeeded missing paymentIntentId: eventType={}", eventType);
                }
            }
            case "payment_intent.processing" ->
                log.info("Webhook: payment intent processing confirmed by gateway: eventType={}", eventType);
            case "payment_intent.payment_failed" -> {
                // L19 — the closed loop: a failed payment now flips the local
                // intent/payment to FAILED (event + cache invalidation) instead
                // of dying as a log line while the booking stays "paid".
                if (paymentIntentId != null) {
                    log.warn("Webhook dispatch: payment_intent.payment_failed for intent {}", paymentIntentId);
                    paymentIntentSettlementService.fail(paymentIntentId, inboxRow);
                } else {
                    log.warn("Webhook payment_intent.payment_failed missing paymentIntentId: eventType={}", eventType);
                }
            }
            // Row 15 (agent findings 2026-10-26T11:43 export): the provider's
            // own terminal resolution for an intent IT cancelled or let
            // expire — no money moved, so a CANCELLATION_PENDING abandonment
            // resolves to FAILED through the settlement's own edge. Every
            // other state is the settlement's idempotent no-op read (the
            // pre-fix dispatch ignored these types entirely — a logged
            // default; the resolution only ever touches the abandonment).
            case "payment_intent.canceled", "payment_intent.expired" -> {
                if (paymentIntentId != null) {
                    log.info("Webhook dispatch: {} for intent {}", eventType, paymentIntentId);
                    paymentIntentSettlementService.resolveAbandonment(paymentIntentId, inboxRow);
                } else {
                    log.warn("Webhook {} missing paymentIntentId — nothing to resolve", eventType);
                }
            }
            case "refund.created", "refund.updated" -> {
                // CodeRabbit round 6: the IDENTITY vehicle for a refund that
                // SUCCEEDED asynchronously after its pending creation — the
                // Refund object itself carries the operation key. Books stay
                // with charge.refunded's cumulative sync; this path settles
                // the matched SUBMITTED operation only. A pending refund's
                // snapshot carries no identities (not execution evidence).
                if (refund != null && paymentIntentId != null && !refund.executedRefunds().isEmpty()) {
                    log.info("Webhook dispatch: {} for intent {} carrying {} executed refund identity/identities",
                            eventType, paymentIntentId, refund.executedRefunds().size());
                    boolean settledAny = settleRefundOperations(paymentIntentId, refund.executedRefunds());
                    // CodeRabbit round 10 (data integrity — the books-sync
                    // precondition): a Refund object carries its OWN amount,
                    // never the charge's cumulative, and Stripe does not
                    // guarantee webhook delivery order — this identity event
                    // can land BEFORE the charge.refunded cumulative whose
                    // books-sync it assumed. Settling EXECUTED on that
                    // arrival while the books still lag would let a caller's
                    // reconciliation answer pass on an independent earlier
                    // refund's arithmetic alone (the round-10 inline finding:
                    // books 1000 satisfied 1000 >= 0 + 500 while the true
                    // total including this operation's refund is 1500). The
                    // remote cumulative is therefore fetched LIVE from the
                    // channel — the same authoritative read the charge.refunded
                    // sync applies — and the books sync to it HERE, before any
                    // re-completion reads them. The old (no-channel or
                    // unlinked) paths keep their no-op contract; a null read
                    // means the provider answered no charge yet (nothing
                    // refundable to invent).
                    // Round 11 (the redelivery-after-read-failure window):
                    // settledAny ALSO covers an identity matching an
                    // already-EXECUTED record — markExecuted commits in its own
                    // REQUIRES_NEW journal before a failing live read rolls the
                    // carrier back and deletes the inbox row, so the redelivery
                    // is the one vehicle that can finally sync the books; it
                    // must not be skipped for lacking a NEW transition.
                    if (settledAny && externalId != null) {
                        PspChannel channel = pspChannel.getIfAvailable();
                        if (channel != null) {
                            Long remoteTotal = channel.readRemoteRefundTotalCents(externalId);
                            if (remoteTotal != null) {
                                log.info("Webhook {} settled an operation for intent {} — syncing the books"
                                        + " to the live remote cumulative {} cents before any reconciliation",
                                        eventType, paymentIntentId, remoteTotal);
                                syncRemoteRefund(paymentIntentId, remoteTotal);
                            }
                        }
                    }
                } else {
                    log.debug("Webhook {} without an executed refund identity or resolvable intent: "
                            + "nothing to settle", eventType);
                }
            }
            case "charge.refunded" -> {
                // L19 — the async safety net: refunds completed at the provider
                // (including dashboard-created ones) sync the local books to
                // the remote cumulative actual. Best-effort by design (roadmap
                // debt D4): an unresolvable intent is warned and acknowledged,
                // never rejected into a retry loop.
                if (refund != null && paymentIntentId != null) {
                    log.info("Webhook dispatch: charge.refunded for intent {} cumulative {} cents",
                            paymentIntentId, refund.refundedAmountCents());
                    syncRemoteRefund(paymentIntentId, refund.refundedAmountCents(),
                            refund.executedRefunds());
                } else {
                    log.warn("Webhook charge.refunded without refund snapshot or resolvable intent: eventType={}",
                            eventType);
                }
            }
            default ->
                log.debug("Unhandled webhook event type: {}", eventType);
        }
    }

    @Transactional(readOnly = true)
    @Cacheable("paymentIntents")
    public PaymentIntent getIntent(UUID id) {
        return paymentIntentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Payment intent not found: " + id));
    }

    @Transactional(readOnly = true)
    public Page<PaymentIntent> listIntents(Pageable pageable) {
        return paymentIntentRepository.findAll(pageable);
    }

    @Transactional(readOnly = true)
    public Page<PaymentSummary> listIntentsSummaries(Pageable pageable) {
        return paymentIntentRepository.findAllSummariesBy(pageable).map(this::toPaymentSummaryFromView);
    }

    /**
     * The unified finance-operator read model's search (payments plan
     * Phase 1 — "investigate any origin by a single search"): the AND of
     * every present field, over the specification mechanism the repository
     * already exposes. The neutral search is the plain list — the caller
     * decides which surface it answers, this method only composes
     * predicates.
     */
    @Transactional(readOnly = true)
    @Override
    public Page<PaymentSummary> searchIntentsSummaries(PaymentIntentSearch search, Pageable pageable) {
        if (search == null || search.isNeutral()) {
            return listIntentsSummaries(pageable);
        }
        // The status word is validated by the vocabulary's owner — a typo
        // answers the house 400, never a silent zero-match page (the
        // seam carries words; the enum stays inside the module).
        if (search.status() != null) {
            try {
                PaymentIntentStatus.valueOf(search.status());
            } catch (IllegalArgumentException unknownWord) {
                throw new BadRequestException("Unknown payment status: " + search.status()
                        + " — the state machine's vocabulary is: " + java.util.Arrays.toString(
                                PaymentIntentStatus.values()));
            }
        }
        Specification<PaymentIntent> spec = PaymentIntentSpecifications.fromSearch(search);
        return paymentIntentRepository.findAll(spec, pageable)
                .map(this::toPaymentSummary);
    }

    /**
     * W11 (the origin-state matrix's G5 closure — ADR-0013 D3): the
     * settlement-eligibility operational read — a pure delegation to the
     * law's owner ({@link SettlementEligibilityService}), exactly the way
     * the settlement command delegates to its own extracted bean. The
     * admin authorization gate lives on the consuming controller surface
     * (the financial-facts read's own rule); this method is the read
     * itself — no mutation, no events, no money movement (ADR-0013 D4).
     */
    @Override
    @Transactional(readOnly = true)
    public SettlementEligibilityReport settlementEligibility(UUID providerId, String origin, Pageable pageable) {
        return settlementEligibilityService.eligibility(providerId, origin, pageable);
    }

    private PaymentSummary toPaymentSummaryFromView(PaymentIntentSummaryView view) {
        return new PaymentSummary(
                view.getId(),
                view.getBookingId(),
                view.getAdCampaignId(),
                view.getOrderId(),
                view.getLoanId(),
                view.getConsumerId(),
                view.getAmountCents(),
                view.getCurrency(),
                view.getOrigin(),
                view.getStatus().name(),
                view.getRefundedAmountCents(),
                view.getCommissionRate(),
                view.getPspIntentId(),
                view.getCreatedAt(),
                view.getUpdatedAt()
        );
    }

    @Transactional(readOnly = true)
    public PaymentSummary getIntentSummary(UUID id) {
        return toPaymentSummary(getIntent(id));
    }

    @Transactional(readOnly = true)
    public PaymentIntent getIntentForUser(UUID id, Authentication authentication) {
        PaymentIntent intent = getIntent(id);
        verifyConsumerOwnership(intent, authentication);
        return intent;
    }

    @PreAuthorize("hasRole('CONSUMER')")
    public PaymentIntent createIntent(UUID bookingId, UUID consumerId, String idempotencyKey) {
        // The caller-selected key namespace is CLOSED to the server's own
        // deterministic payable keys (CodeRabbit agent findings, rows
        // 17/18): booking callers choose their keys, while the order and
        // loan checkout paths derive theirs as "order-{orderId}" /
        // "loan-{loanId}" — a booking key that pre-occupies the derived
        // namespace could make a cheaper booking intent satisfy an order's
        // or loan's payment gate. The prefix refusal is the structural
        // isolation; the origin+payable verification on the reuse paths is
        // the defense in depth (the same two-layer model the V81 unique
        // index rides behind the friendly gate).
        if (idempotencyKey != null && isServerPayableKey(idempotencyKey)) {
            throw new ConflictException("Idempotency key '" + idempotencyKey
                    + "' is reserved for a server-generated payable — booking callers must choose their own key");
        }
        // Idempotency: return existing intent if same key
        if (idempotencyKey != null) {
            var existing = paymentIntentRepository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                if (!existing.get().getConsumerId().equals(consumerId)) {
                    throw new AccessDeniedException("Idempotency key belongs to another consumer");
                }
                return existing.get();
            }
        }

        BookingInfo bookingInfo = bookingParticipantProvider.getBookingInfo(bookingId);
        bookingInfo.requireParticipant(consumerId);
        bookingInfo.requireStatus("CONFIRMED", "create payment intent");

        // R4 (comprehensive-review-ar-fix plan §4/R4 — one collectible
        // attempt per booking): a fresh intent requires the booking's
        // previous attempt to have FAILED or been CANCELLED — any other
        // live row blocks the creation. The pre-fix code's only dedup
        // surface was the CALLER-SUPPLIED (optional) idempotency key, so
        // multiple intents per booking were reachable by construction and
        // processing each charged the booking again. The guard is the
        // friendly failure; the partial unique index
        // uq_payment_intents_one_active_attempt (V81) is the concurrency
        // backstop for the race past it (the V67 house shape).
        paymentIntentRepository
                .findFirstByBookingIdAndStatusNotInOrderByCreatedAtDescIdDesc(
                        bookingId, PaymentIntentStatus.RETRYABLE)
                .ifPresent(blocking -> {
                    throw new ConflictException(
                            "Booking " + bookingId + " already has a payment intent in state "
                                    + blocking.getStatus() + " (" + blocking.getId()
                                    + ") — a new attempt requires the previous one to have failed"
                                    + " or been cancelled");
                });

        PaymentIntent intent = PaymentIntent.create(bookingId, consumerId, bookingInfo.priceCents(),
                bookingInfo.currency(), idempotencyKey, commissionProperties.rate());
        PaymentIntent saved = paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(saved.getId(), "INITIATED"));
        return saved;
    }

    /**
     * W5 (yelp-level plan §5 — the ads & billing wave, G24): the ad bill's
     * intent — the plan's «وظيفة خصم دورية تُصدر نية دفع». The payer is the
     * PROVIDER (the campaign's advertiser), the booking coupling is lifted
     * the W1 way (origin + cross-column CHECK, V103), and idempotency is
     * the DETERMINISTIC window key {@code ad-debit-{campaignId}-{windowStart}}
     * — the column's own UNIQUE index rejects the replay of a settled
     * window, the plan's structural answer to «إعادة المحاولة أو تداخل
     * الجدولة يستحيلان معًا».
     *
     * <p>Replay of an existing key returns the existing intent (the
     * BOOKING path's own contract); a mismatched payer rejects with
     * ACCESS_DENIED (the same ownership law). Settlement rides the
     * existing surfaces — the admin {@code confirmIntent} today, the PSP
     * webhook when E1 (Stripe) lands — the provider-facing pay flow is
     * that wave's concern, not this one's.</p>
     */
    public PaymentIntent createAdIntent(UUID providerId, UUID campaignId, LocalDate windowStart,
                                        long amountCents, String currency, String idempotencyKey) {
        if (idempotencyKey != null) {
            var existing = paymentIntentRepository.findByIdempotencyKey(idempotencyKey);
            if (existing.isPresent()) {
                if (!existing.get().getConsumerId().equals(providerId)) {
                    throw new AccessDeniedException("Idempotency key belongs to another payer");
                }
                // Agent findings 2026-10-26T13:11 export, row 39: the replay
                // decision must return THE window's own payable — a
                // same-payer intent from the caller-writable booking
                // namespace that pre-occupied the key must never satisfy
                // the ad bill's line (the billing event would be treated
                // as handled while its AD intent was never created). The
                // complete binding check (origin, campaign, amount,
                // currency) mirrors the loan settlement's own
                // authoritative-payable verification — the honest refusal
                // on any mismatch, never a silent adoption of unrelated
                // money. The booking surface's own prefix refusal
                // (isServerPayableKey) is the structural isolation layer;
                // this is the defense in depth on the reuse path.
                PaymentIntent found = existing.get();
                if (!PaymentIntent.ORIGIN_AD.equals(found.getOrigin())
                        || !campaignId.equals(found.getAdCampaignId())
                        || found.getAmountCents() == null || found.getAmountCents() != amountCents
                        || found.getCurrency() == null || !found.getCurrency().equals(currency)) {
                    throw new ConflictException("Idempotency key '" + idempotencyKey
                            + "' is held by a non-matching payment intent (" + found.getId()
                            + ", origin=" + found.getOrigin() + ") — the ad window's payable"
                            + " cannot be satisfied by it");
                }
                return found;
            }
        }
        if (amountCents <= 0) {
            // The billing run never emits zero-window events (no charge row,
            // no event); the guard keeps the surface honest on its own terms.
            throw new ConflictException("An ad bill intent requires a positive amount: " + amountCents + " cents");
        }
        PaymentIntent intent = PaymentIntent.createForAds(providerId, campaignId,
                amountCents, currency, idempotencyKey, commissionProperties.rate());
        PaymentIntent saved = paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(saved.getId(), "INITIATED"));
        return saved;
    }

    /**
     * Stage 6 (ADR-0002): the order-checkout intent — the
     * {@code createAdIntent} twin verbatim: the deterministic
     * {@code order-{orderId}} idempotency key is the first line of
     * defense (the replay answers the SAME intent), the V184
     * order_id UNIQUE constraint is the concurrency backstop, and the INITIATED
     * event keeps the notification vocabulary continuous.
     */
    public PaymentIntent createOrderIntent(UUID orderId, UUID consumerId,
                                           long amountCents, String currency) {
        String idempotencyKey = "order-" + orderId;
        // The part-1 review note: normalize ONCE, before the lookup — a
        // retry arriving as "sar" (or null) must meet the stored "SAR" as
        // the SAME payable, never a 409; the entity factory's own
        // normalization/default is the authority, applied here so the
        // replay comparison and the creation both see the one form.
        String normalizedCurrency = Currencies.normalizeOrDefault(currency, Currencies.DEFAULT_CODE);
        var existing = paymentIntentRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            PaymentIntent found = existing.get();
            if (!found.getConsumerId().equals(consumerId)) {
                throw new AccessDeniedException("Idempotency key belongs to another payer");
            }
            // CodeRabbit agent findings, row 18: the deterministic order key
            // must return THE order's own payable — a same-payer intent that
            // pre-occupied the key (any origin, any amount) must never
            // satisfy this order's payment gate. The complete binding check
            // mirrors the delivery settlement's own authoritative-payable
            // verification (DeliveryService.onPaymentStateChanged): origin,
            // subject, amount, and currency must ALL match, else the honest
            // refusal — money never moves on a mismatched identifier.
            if (!PaymentIntent.ORIGIN_ORDER.equals(found.getOrigin())
                    || !orderId.equals(found.getOrderId())
                    || found.getAmountCents() == null || found.getAmountCents() != amountCents
                    || found.getCurrency() == null || !found.getCurrency().equals(normalizedCurrency)) {
                throw new ConflictException("Idempotency key '" + idempotencyKey
                        + "' is held by a non-matching payment intent (" + found.getId()
                        + ", origin=" + found.getOrigin() + ") — the order's payable"
                        + " cannot be satisfied by it");
            }
            return found;
        }
        if (amountCents <= 0) {
            throw new ConflictException("An order intent requires a positive amount: " + amountCents + " cents");
        }
        PaymentIntent intent = PaymentIntent.createForOrder(orderId, consumerId,
                amountCents, normalizedCurrency, idempotencyKey, commissionProperties.rate());
        PaymentIntent saved = paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(saved.getId(), "INITIATED"));
        return saved;
    }

    /** Unique delivery payable resolved from the delivery domain's persisted quote. */
    @Observed(name = "payment.delivery-intent.create")
    public PaymentIntent createDeliveryIntent(UUID deliveryRequestId, UUID requesterId, long amountMinor, String currency) {
        if (deliveryRequestId == null || requesterId == null || amountMinor <= 0
                || currency == null || !currency.trim().matches("[A-Za-z]{3}")) {
            throw new ConflictException("Delivery request, payer, positive amount and ISO currency are required");
        }
        String normalizedCurrency = currency.trim().toUpperCase(java.util.Locale.ROOT);
        String key = "delivery-" + deliveryRequestId;
        var existing = paymentIntentRepository.findByIdempotencyKey(key);
        if (existing.isPresent()) {
            PaymentIntent intent = existing.get();
            if (!requesterId.equals(intent.getConsumerId()) || !deliveryRequestId.equals(intent.getDeliveryRequestId())
                    || !PaymentIntent.ORIGIN_DELIVERY.equals(intent.getOrigin())
                    || intent.getAmountCents() != amountMinor || !normalizedCurrency.equals(intent.getCurrency())) {
                throw new ConflictException("Delivery payment idempotency key conflicts with the authoritative payable");
            }
            return intent;
        }
        PaymentIntent saved = paymentIntentRepository.save(PaymentIntent.createForDelivery(
                deliveryRequestId, requesterId, amountMinor, normalizedCurrency, key));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), saved.getId()));
        return saved;
    }

    /**
     * Stage 8 (ADR-0004): the loan-fee intent — the order-checkout twin
     * verbatim (the deterministic {@code loan-{loanId}} key is the first
     * line of defense, the V200 loan_id UNIQUE constraint the backstop).
     */
    public PaymentIntent createLoanIntent(UUID loanId, UUID borrowerId,
                                          long amountCents, String currency) {
        String idempotencyKey = "loan-" + loanId;
        // The part-1 review note (the order path's twin): normalize ONCE,
        // before the lookup — a retry arriving as "sar" (or null) must meet
        // the stored "SAR" as the SAME payable, never a 409; the entity
        // factory's own normalization/default is the authority, applied
        // here so the replay comparison and the creation both see the one
        // form.
        String normalizedCurrency = Currencies.normalizeOrDefault(currency, Currencies.DEFAULT_CODE);
        var existing = paymentIntentRepository.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) {
            PaymentIntent found = existing.get();
            if (!found.getConsumerId().equals(borrowerId)) {
                throw new AccessDeniedException("Idempotency key belongs to another payer");
            }
            // CodeRabbit agent findings, row 17: the deterministic loan key
            // must return THE loan's own payable — a same-borrower booking
            // intent that pre-occupied the key must never satisfy the loan's
            // paid gate. The complete binding check (origin, subject,
            // amount, currency) mirrors the delivery settlement's own
            // authoritative-payable verification; the honest refusal on any
            // mismatch, never a silent link of unrelated money.
            if (!PaymentIntent.ORIGIN_LOAN.equals(found.getOrigin())
                    || !loanId.equals(found.getLoanId())
                    || found.getAmountCents() == null || found.getAmountCents() != amountCents
                    || found.getCurrency() == null || !found.getCurrency().equals(normalizedCurrency)) {
                throw new ConflictException("Idempotency key '" + idempotencyKey
                        + "' is held by a non-matching payment intent (" + found.getId()
                        + ", origin=" + found.getOrigin() + ") — the loan's payable"
                        + " cannot be satisfied by it");
            }
            return found;
        }
        if (amountCents <= 0) {
            throw new ConflictException("A loan intent requires a positive amount: " + amountCents + " cents");
        }
        PaymentIntent intent = PaymentIntent.createForLoan(loanId, borrowerId,
                amountCents, normalizedCurrency, idempotencyKey, commissionProperties.rate());
        PaymentIntent saved = paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(saved.getId(), "INITIATED"));
        return saved;
    }

    /**
     * The server-generated payable-key namespace (CodeRabbit agent findings,
     * rows 17/18): the order, loan, delivery, and ad-bill checkout paths
     * DERIVE their idempotency keys from the payable's identity
     * ({@code order-}/{@code loan-}/{@code delivery-}/{@code ad-debit-}
     * prefixes), while the booking path lets the CALLER choose the key. A
     * caller-selected key that pre-occupies a derived namespace could make
     * an unrelated cheaper intent satisfy that payable's payment gate, so
     * the booking surface refuses the reserved prefixes outright — the
     * structural isolation layer; the complete origin+payable verification
     * on each derived key's reuse path is the defense in depth.
     */
    private static boolean isServerPayableKey(String key) {
        return key.startsWith("order-") || key.startsWith("loan-")
                || key.startsWith("delivery-") || key.startsWith("ad-debit-");
    }

    /**
     * Result of processing a payment intent: the local intent plus the PSP
     * client secret when the real channel is bound (the calling client needs
     * it to complete the payment on the provider side). Null clientSecret =
     * channel inert, existing behavior.
     */
    public record ProcessIntentResult(PaymentIntent intent, String clientSecret) {}

    @Observed(name = "payment.process")
    @PreAuthorize("hasRole('CONSUMER')")
    @Retry(name = "paymentProcessing")
    @CircuitBreaker(name = "paymentProcessing")
    @ConcurrencyLimit(5)
    public ProcessIntentResult processIntent(UUID id, Authentication authentication) {
        PaymentIntent intent = getIntentForUser(id, authentication);
        intent.markProcessing();
        // Real channel (roadmap B3): create the remote intent when the PSP is
        // bound. The idempotency key is derived from the local intent id, so
        // retries replay the SAME remote intent (official idempotency-key
        // contract) instead of double-charging the flow.
        PspChannel channel = pspChannel.getIfAvailable();
        String clientSecret = null;
        if (channel != null) {
            var remote = channel.createRemoteIntent(
                    intent.getId(), intent.getAmountCents(), intent.getCurrency(),
                    "marketplace-intent-" + intent.getId());
            intent.assignPspIntentId(remote.pspIntentId());
            clientSecret = remote.clientSecret();
        }
        Payment payment = Payment.create(intent.getId(), intent.getAmountCents());
        paymentRepository.save(payment);
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), id));
        return new ProcessIntentResult(intent, clientSecret);
    }

    /**
     * Admin command shell (POST /intents/{id}/confirm): the role check
     * lives HERE — on the command surface — while the domain transition
     * lives in {@link PaymentIntentSettlementService} (N2: the pre-fix
     * self-invocation from the webhook dispatch bypassed this proxy, so
     * the {@code @PreAuthorize} below read as a boundary that one path
     * silently went around). The webhook reaches the same domain
     * transition with provider-signature authorization instead.
     */
    @PreAuthorize("hasRole('ADMIN')")
    public PaymentIntent confirmIntent(UUID id, String externalId) {
        return paymentIntentSettlementService.confirm(id, externalId);
    }

    @Observed(name = "payment.cancel")
    @PreAuthorize("hasRole('CONSUMER')")
    public PaymentIntent cancelIntent(UUID id, Authentication authentication) {
        PaymentIntent intent = getIntentForUser(id, authentication);
        intent.cancel();
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), id));
        return intent;
    }

    @PreAuthorize("hasRole('ADMIN')")
    @Retry(name = "paymentProcessing")
    public RefundedPayment refundPayment(UUID paymentId) {
        return refundPayment(paymentId, null, null);
    }

    @PreAuthorize("hasRole('ADMIN')")
    @Retry(name = "paymentProcessing")
    public RefundedPayment refundPayment(UUID paymentId, @Min(1) Long amountCents) {
        return refundPayment(paymentId, amountCents, null);
    }

    /**
     * S7 carrier (the {@link ProcessIntentResult} shape): the refunded
     * payment together with its intent — the response layer needs the
     * intent's ISO 4217 currency to answer a complete money shape, and the
     * refund flow already loads both in one transaction. Domain consumers
     * (the dispute refund adapter) read {@link #payment()}.
     */
    public record RefundedPayment(Payment payment, PaymentIntent intent) {}

    /**
     * A stable refund-operation scope — the idempotency key's operation
     * identity when a domain's refund MUST replay identically across a
     * rollback-then-retry window.
     *
     * <p><b>V230's return edge (amount-bound):</b> a completing RETURN
     * passes its own id; its key carries the return's own fixed amount —
     * one return, one remote refund, replayed safely on retry (the
     * state-derived key drifts when a sibling return advances the
     * cumulative total between a rollback and its retry).</p>
     *
     * <p><b>The dispute twin (agent findings 2026-10-26, row 35 —
     * FROZEN):</b> a booking dispute's refund passes the DISPUTE id, and
     * its key carries NO amount: one dispute is ONE refund operation, the
     * approved amount freezes at first execution, and every retry
     * reconciles against the operation itself — the PSP replays the
     * already-executed refund instead of submitting a new one under a new
     * key. The pre-fix path kept the state-derived key (payment +
     * refunded-so-far + amount), so after a rollback the webhook's
     * cumulative sync changed the refunded-so-far leg, the retry derived a
     * NEW key, and the same partial refund was paid at the provider
     * TWICE. The pre-channel over-refund guards stay exactly where they
     * are — the honest money-safety ceiling the V230 return edge accepts
     * verbatim.</p>
     */
    public record StableRefundScope(String kind, UUID operationId) {

        /** V230's return edge: the key carries the return's own amount. */
        public static StableRefundScope forReturn(UUID returnId) {
            return new StableRefundScope("return", returnId);
        }

        /** Row 35's dispute twin: the key freezes the operation, amount-less. */
        public static StableRefundScope forDispute(UUID disputeId) {
            return new StableRefundScope("dispute", disputeId);
        }

        /**
         * Row 15's abandonment twin (agent findings 2026-10-26T11:43
         * export): the operation is the ABANDONED INTENT itself, always a
         * full-capture refund, amount-less — one abandonment, one remote
         * refund, forever, across every registry resubmission.
         */
        public static StableRefundScope forAbandonment(UUID paymentIntentId) {
            return new StableRefundScope("abandonment", paymentIntentId);
        }

        String idempotencyKey(UUID paymentId, Long amountCents) {
            if ("return".equals(kind)) {
                return returnScopedRefundIdempotencyKey(paymentId, operationId, amountCents);
            }
            if ("abandonment".equals(kind)) {
                return abandonmentScopedRefundIdempotencyKey(paymentId, operationId);
            }
            return disputeScopedRefundIdempotencyKey(paymentId, operationId);
        }
    }

    /**
     * The V230 return-scoped refund edge (the review's Major finding): a
     * completing RETURN passes its own id as the idempotency key's STABLE
     * scope. The state-derived key (payment + refunded-so-far + amount)
     * drifts when a sibling return's refund advances the cumulative total
     * between a rollback and its retry — the retry then derives a NEW key
     * and the PSP refunds the same return twice. The return-scoped key is
     * stable across that window: one return, one remote refund, replayed
     * safely on retry. The full-refund path keeps the state-derived key
     * (null scope) — its own scope is single-shot.
     *
     * <p><b>A4 (adversarial review 2026-11-10, owner-gate batch 6b — the
     * direct B2 fix):</b> this is the overload the transactional CARRIERS
     * call (the return's {@code OrderRefundAdapter} from
     * {@code OrderReturnsService.complete}, the dispute's
     * {@code PaymentRefundAdapter} from the resolve) — and it runs under
     * {@code @Retry}. Under the default REQUIRED propagation a first
     * attempt that throws a retryable channel exception crosses this
     * method's boundary and marks the SHARED carrier transaction
     * rollback-only (Spring Framework Reference, Declarative Transaction
     * Management: a runtime exception thrown through a participating
     * REQUIRED scope marks the whole transaction rollback-only — the
     * successful retry then joins the same poisoned transaction and
     * commits nothing, surfacing {@code UnexpectedRollbackException} at
     * the carrier's commit, AFTER the remote refund executed).
     * {@code REQUIRES_NEW} breaks the poisoning at the root — the SAME
     * pattern the settlement twin applied
     * ({@code PaymentIntentSettlementService.confirm}, CodeRabbit #431)
     * and the four auto-refund siblings in this class carry: each retry
     * attempt owns its own transaction, a failed attempt rolls back only
     * itself, and the carrier is never marked. The dispute journal's own
     * REQUIRES_NEW freeze/EXECUTED records already survive this carrier's
     * rollback by construction.</p>
     */
    @PreAuthorize("hasRole('ADMIN')")
    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public RefundedPayment refundPayment(UUID paymentId, @Min(1) Long amountCents,
                                         StableRefundScope idempotencyScope) {
        Payment payment = paymentRepository.findById(paymentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment not found: " + paymentId));
        // F-001 follow-up round 11 (CodeRabbit, the reconciled-dispute
        // Major): the round-10 refundability door moved DOWN from here —
        // its old position refused BEFORE the dispute branch could answer
        // an EXECUTED operation's reconciled truth, so a retry of a dispute
        // whose full refund executed AND synced (the payment reached
        // REFUNDED — exactly the booksSynced terminal the executed-match
        // gate reads) was rejected at the door and the dispute could never
        // complete its own resolution. The door now sits INSIDE the dispute
        // branch — after the amount-freeze check and the executed-reconciled
        // answer, BEFORE the freeze — and refundThroughChannel keeps the
        // general belt for every other path (before any journaling or
        // provider call). An un-captured payment (PENDING — a refund
        // requested after processIntent but before the capture) still has
        // nothing to refund at the provider, whose EXCEPTION-shaped
        // rejection never reaches the definitive-rejection recording, and
        // the same door still refuses FAILED (never captured) and REFUNDED
        // (nothing left to refund) payments before any durable attempt.
        // F-001 follow-up (CodeRabbit full review on de08808, Minor): the
        // refund's own serialization half. The intent loads under the row's
        // PESSIMISTIC_WRITE BEFORE the provider call, and this transaction
        // holds the lock through the remote refund and the local books
        // write — the pre-fix window (provider already returned the money,
        // local row still SUCCEEDED) let the fulfillment gate's locked read
        // pass on stale capture truth and fulfill a refunded order. With
        // both halves under one lock: the refund commits first -> the
        // gate's read answers the refunded truth and fulfillment refuses;
        // the gate commits first -> the refund lands on the FULFILLED
        // order, the legitimate fulfill-then-refund order (the money WAS
        // captured at fulfillment time). Every synchronous refund edge
        // (the admin path, the V230 return, the dispute) funnels through
        // this method, so one locked load serializes them all; the
        // auto-refund listeners (order/booking/loan/delivery cancellation)
        // only ever refund intents whose order the state machine already
        // made unfulfillable, so their plain loads stay correct.
        PaymentIntent intent = paymentIntentRepository.findByIdForUpdate(payment.getPaymentIntentId())
                .orElseThrow(() -> new ResourceNotFoundException("Payment intent not found: " + payment.getPaymentIntentId()));

        // Review round 1 (the payments trio): a dispute-scoped refund rides
        // the durable operation journal — born in its own REQUIRES_NEW
        // transaction at the FIRST submission, so it survives the resolve
        // transaction's rollback window that is exactly where the remote
        // refund executed. Three guards, one record:
        //   * the amount freeze — the operation's amount is the FIRST
        //     VALID submission's amount forever (review round 2: the cap
        //     validates the request BEFORE the record is created, so an
        //     over-cap first submission poisons nothing); a re-approval
        //     carrying a different amount is rejected BEFORE the provider
        //     call (the amount-less dispute key plus different params is
        //     a request Stripe's idempotency contract rejects outright,
        //     leaving the retry forever unable to complete);
        //   * the executed-match — the operation's own EXECUTED record
        //     (the provider's success answer for THIS operation, with the
        //     remote refund's identity) is the ONLY execution proof
        //     (review round 2: the books' cumulative arithmetic can be
        //     satisfied by an INDEPENDENT refund while this operation
        //     never sent): the retry returns the reconciled state instead
        //     of re-applying a cap that would reject the very refund that
        //     executed (the dispute-stuck-open window) or re-submitting
        //     an executed operation after the provider's 24-hour
        //     idempotency-record expiry (the double-refund window);
        //   * the freeze-reuse — an unexecuted retry re-submits with the
        //     frozen amount, so the key's params never drift.
        if (idempotencyScope != null && "dispute".equals(idempotencyScope.kind())) {
            // CodeRabbit round 7: the shared journal gate — the freeze/cap/
            // books-sync discipline both scoped rides share, one helper. The
            // scope's own policy: the DISPUTE key is amount-less, so a
            // mismatched re-approval is rejected outright (a different amount
            // is a new decision, never a re-submission under the same key).
            ScopedJournalRide ride = rideScopedRefundJournal(payment, intent,
                    idempotencyScope.idempotencyKey(payment.getId(), amountCents),
                    amountCents, "dispute", true);
            if (ride.reconciled()) {
                return new RefundedPayment(payment, intent);
            }
            amountCents = ride.effectiveAmountCents();
        }

        // CodeRabbit round 1 on #828 (major — data integrity): the RETURN
        // scope's own executed-proof, the dispute twin's discipline verbatim.
        // The refund runs in THIS method's REQUIRES_NEW transaction, so it
        // survives the carrier's (OrderReturnsService.complete) rollback —
        // but the pre-fix re-completion hit the COMMON cap checks BELOW
        // first: the books already carry the executed refund (2000 of a
        // 3000 payment), the re-completion carries the return's own frozen
        // amount (2000), and 2000 + 2000 > 3000 rejected the very refund
        // that executed — the return could never complete (it stays
        // RECEIVED forever, its money already gone). The journal's own
        // EXECUTED record — written when the provider answered success for
        // THIS return's refund — is the execution fact; a retry reads it
        // BEFORE any cap and returns the reconciled state. An unexecuted
        // retry re-submits with the frozen amount (the key's params never
        // drift); a first submission freezes NOW — after its own cap
        // validation, before the record is created (the freeze-order rule).
        if (idempotencyScope != null && "return".equals(idempotencyScope.kind())) {
            // CodeRabbit round 7: the SAME shared journal gate. The return
            // scope's own policy: the key EMBEDS the return's amount, so the
            // frozen amount and the request's coincide by construction — the
            // mismatch rejection stays the dispute's (amount-less key) own.
            ScopedJournalRide ride = rideScopedRefundJournal(payment, intent,
                    idempotencyScope.idempotencyKey(payment.getId(), amountCents),
                    amountCents, "return", false);
            if (ride.reconciled()) {
                return new RefundedPayment(payment, intent);
            }
            amountCents = ride.effectiveAmountCents();
        }

        long alreadyRefunded = payment.getRefundedAmountCents();
        if (amountCents != null) {
            if (alreadyRefunded + amountCents > payment.getAmountCents()) {
                throw new ConflictException("Refund amount exceeds payment amount");
            }
            if (intent.getRefundedAmountCents() + amountCents > intent.getAmountCents()) {
                throw new ConflictException("Refund amount exceeds intent amount");
            }
        }
        // L19/R1 — the closed money loop through the ONE refund contract: when
        // the real channel is bound AND the intent is linked to a remote
        // intent, the refund is created at the provider with a derived
        // idempotency key and the local books reflect the remote cumulative
        // actual. Not linked = the intent never left the house
        // (internal/test money) — nothing remote to refund; no channel = the
        // documented inert path. Either way the existing internal flow below
        // stays byte-compatible. The booking-cancellation listener's full
        // refund (refundFully) routes through the SAME contract — one
        // behavior for one financial operation, no dual paths.
        RemoteRefundOutcome outcome = refundThroughChannel(payment, intent, amountCents, idempotencyScope);
        switch (outcome) {
            case PENDING_AT_PROVIDER -> {
                // Remote refund created but not completed: local books await
                // the charge.refunded webhook (the async safety net).
                return new RefundedPayment(payment, intent);
            }
            case SYNCED -> {
                paymentIntentRepository.save(intent);
                eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), intent.getStatus().name()));
                eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
                return new RefundedPayment(payment, intent);
            }
            case NO_CHANNEL -> {
                // fall through to the documented inert local path below
            }
        }
        boolean isFullRefund = (amountCents == null || alreadyRefunded + amountCents == payment.getAmountCents());
        if (isFullRefund) {
            payment.markRefunded();
            intent.markRefunded();
        } else {
            payment.markPartiallyRefunded(amountCents);
            intent.markPartiallyRefunded(amountCents);
        }
        paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), intent.getStatus().name()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
        return new RefundedPayment(payment, intent);
    }

    /**
     * Applies the remote cumulative actual to the local rows: full when the
     * provider says everything is refunded, partial otherwise. The remote
     * number is authoritative (roadmap L19 acceptance 3) — the local books
     * follow the money at the PSP even when refunds happened outside this
     * service.
     */
    private void applyRemoteRefund(Payment payment, PaymentIntent intent, long remoteRefundedTotalCents) {
        boolean fullRemote = remoteRefundedTotalCents >= payment.getAmountCents();
        // Idempotent by construction: the fields are SET to the provider's
        // cumulative total, never incremented, so re-applying the SAME total
        // must be a no-op, not a state-machine violation (REFUNDED ->
        // REFUNDED is not a transition). The webhook path guards this inline
        // (its alreadySynced check); the #828 round-2 settle replay reaches
        // this primitive with books the charge.refunded event already synced.
        boolean alreadyApplied = payment.getRefundedAmountCents() == remoteRefundedTotalCents
                && intent.getRefundedAmountCents() == remoteRefundedTotalCents
                && payment.getStatus() == (fullRemote ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED);
        if (alreadyApplied) {
            return;
        }
        if (fullRemote) {
            payment.markRefunded();
            intent.markRefunded();
        } else {
            payment.markPartiallyRefundedTotal(remoteRefundedTotalCents);
            intent.markPartiallyRefundedTotal(remoteRefundedTotalCents);
        }
    }

    /**
     * Deterministic refund replay key, derived from the request as the local
     * books see it: the payment, the refunded-so-far state, and the requested
     * amount (or "full"). A retried request (after rollback) re-derives the
     * SAME key and replays the same remote refund instead of double-charging;
     * a NEW refund (state advanced) derives a different key and creates a new
     * remote refund — the official idempotency-key contract.
     */
    static String refundIdempotencyKey(UUID paymentId, long alreadyRefundedCents, Long amountCents) {
        String amount = amountCents == null ? "full" : amountCents.toString();
        return "marketplace-refund-" + paymentId + "-" + alreadyRefundedCents + "-" + amount;
    }

    /**
     * The V230 return-scoped key (the review's Major finding): derived from
     * the payment, the RETURN's id, and the frozen amount — deliberately
     * NOT from the refunded-so-far state. One completing return owns exactly
     * one remote refund: its retried completion (after a rollback whose
     * sibling refund advanced the cumulative total) re-derives the SAME key
     * and replays the same refund at the PSP instead of creating a second
     * one — the official idempotency-key contract, scoped to the RMA edge.
     */
    static String returnScopedRefundIdempotencyKey(UUID paymentId, UUID returnId, Long amountCents) {
        String amount = amountCents == null ? "full" : amountCents.toString();
        return "marketplace-refund-" + paymentId + "-return-" + returnId + "-" + amount;
    }

    /**
     * Row 35 (agent findings 2026-10-26): the dispute refund's FROZEN
     * operation key — one dispute, one remote refund, forever. The key
     * carries NO amount and NO refunded-so-far state: the approved amount
     * freezes at the first execution and every retry (the same decision
     * or a re-approved one) replays the SAME remote refund through the
     * PSP's idempotency contract — the executed refund is reused, never
     * re-submitted under a new key. The rollback window that broke the
     * state-derived key: refund X executes at the PSP inside a resolve
     * transaction that rolls back, the charge.refunded webhook syncs the
     * local books to X, and the retry's state-derived key would have
     * carried the advanced cumulative leg and paid X a second time.
     */
    static String disputeScopedRefundIdempotencyKey(UUID paymentId, UUID disputeId) {
        return "marketplace-refund-" + paymentId + "-dispute-" + disputeId;
    }

    /**
     * Row 15 (agent findings 2026-10-26T11:43 export): the abandonment
     * refund's FROZEN operation key — one abandoned intent, one remote
     * refund, forever, always the full captured amount. The amount-less
     * shape is the dispute twin's law: the operation freezes at first
     * execution and every registry resubmission (worker crash, event
     * redelivery, operator retry) replays the SAME remote refund through
     * the PSP's idempotency contract — the buyer is paid back exactly once
     * no matter how often the recovery re-runs.
     */
    static String abandonmentScopedRefundIdempotencyKey(UUID paymentId, UUID paymentIntentId) {
        return "marketplace-refund-" + paymentId + "-abandonment-" + paymentIntentId;
    }

    /**
     * The outcome of the scoped journal ride: {@code reconciled} marks the
     * already-EXECUTED answer (the caller returns the reconciled state),
     * otherwise the effective amount (the frozen one on a retry, the
     * request's own on a first submission) flows into the common path.
     */
    private record ScopedJournalRide(boolean reconciled, Long effectiveAmountCents) {
    }

    /**
     * The refund operation journal's shared gate (CodeRabbit round 7 on #828,
     * extracted from the two verbatim-duplicated blocks): the executed-proof
     * (the books-sync gate before the reconciled answer — the EXECUTED record
     * survives the caller's rollback by construction, the BOOKS do not), the
     * frozen-amount policy, the cap validation BEFORE the freeze (an over-cap
     * first request freezes nothing — the record is created only after the
     * request validates), and the first VALID submission's freeze in the
     * journal's own REQUIRES_NEW transaction.
     *
     * <p>The scope's own policy is the {@code rejectFrozenAmountMismatch}
     * flag: the DISPUTE key is amount-less, so a mismatched re-approval is
     * rejected outright (a different amount is a new decision, never a
     * re-submission under the same key); the RETURN key embeds the return's
     * amount, so the frozen and requested amounts coincide by construction
     * and the ride simply reuses the frozen one. Everything else — the
     * order, the gates, the messages (modulo the scope label) — is the two
     * blocks' shared discipline verbatim.</p>
     */
    /**
     * CodeRabbit round 12 on #828 (the live-read refresh under the executed
     * answer): the books-sync gate's cumulative arithmetic alone cannot prove
     * THIS operation's money reached the books — an INDEPENDENT event can
     * saturate it while the operation's own settle is still pending (a failed
     * live read rolled the carrier back after the journal's REQUIRES_NEW
     * commit). When the arithmetic passes while the record is EXECUTED, the
     * reconciled answer must stand on books that provably contain the
     * operation's own money, so the LIVE remote cumulative is fetched and
     * applied to the books HERE (the charge.refunded-equivalent sync, through
     * the same {@code readRemoteRefundTotalCents} contract round 10 added) —
     * never a re-submission and never a second remote refund. Returns true
     * when the books NOW satisfy the gate (the live read converged them or
     * the arithmetic already held); false keeps the caller's original
     * wait-for-webhook answer. A null read (no charge yet) changes nothing.
     *
     * <p><b>CodeRabbit round 13 follow-up (the deliberate failure
     * surface):</b> a FAILED read is never a bypass back to the arithmetic —
     * an independent refund can satisfy the arithmetic while THIS
     * operation's money is not in the books, so the gate holds. The
     * operation's EXECUTED record is durable (the journal's own
     * REQUIRES_NEW survives the carrier's rollback by construction): the
     * money is safe, only the PROOF is temporarily unreadable. The read
     * failure therefore surfaces to the {@code refundPayment} caller as the
     * house {@link ServiceUnavailableException} (503 SERVICE_UNAVAILABLE —
     * the same taxonomy the bulkhead-saturation and the unbound-channel
     * precedents use): retryable, told apart from a 500 defect by callers
     * and monitors, and prescribing the retry vehicle — the caller's FRESH
     * re-invocation, the same vehicle the books-sync wait's 409 prescribes.
     * The raw {@code PspChannelException} (a provider outage indistinguishable
     * from a defect at the HTTP layer) never escapes on this path.
     */
    private Boolean refreshBooksThroughLiveRead(PaymentIntent intent, PaymentRefundOperation operation,
            String scopeKind) {
        PspChannel channel = pspChannel.getIfAvailable();
        if (channel == null || intent.getPspIntentId() == null) {
            return null;
        }
        Long remoteTotal;
        try {
            remoteTotal = channel.readRemoteRefundTotalCents(intent.getPspIntentId());
        } catch (PspChannelException e) {
            // the grounding gate HOLDS on a failed read (never the
            // arithmetic's own verdict), and the failure answers the
            // deliberate 503 — the dispute's completion retries, the
            // EXECUTED record stays durable, nothing re-submits
            throw new ServiceUnavailableException(
                    "The " + scopeKind + "'s refund operation " + operation.getIdempotencyKey()
                            + " is EXECUTED and durable at the provider (remote refund "
                            + operation.getRemoteRefundId() + " recorded), but the live books-grounding read failed: "
                            + e.getMessage() + ". The reconciled answer stands on the provider's live"
                            + " cumulative — never the books' arithmetic alone — so retry the resolution;"
                            + " the read is transient and the operation never re-submits.");
        }
        Payment payment = paymentRepository.findByPaymentIntentId(intent.getId()).orElse(null);
        if (payment == null) {
            // A missing local payment is never a reconciled result, even when
            // the provider channel returned a cumulative value.
            return false;
        }
        if (remoteTotal == null) {
            // A configured channel and provider intent already exist on this
            // path. No charge-backed cumulative is not the channel-less case:
            // it is missing live evidence for THIS EXECUTED refund. Local
            // arithmetic can be saturated by an independent refund, so it
            // must not reconcile this operation. Keep the journal pending
            // until the provider exposes its cumulative refund total.
            log.info("The {} refund operation {} is EXECUTED, but the provider has not exposed "
                            + "a charge-backed cumulative yet — reconciliation remains pending",
                    scopeKind, operation.getIdempotencyKey());
            return false;
        }
        long requiredRemoteTotal = operation.getAmountCents() == null
                ? payment.getAmountCents()
                : Math.addExact(operation.getBooksAtSubmitCents(), operation.getAmountCents());
        if (remoteTotal < requiredRemoteTotal) {
            log.info("The {} refund operation {} is EXECUTED, but live provider cumulative {} cents is below"
                            + " the required {} cents — reconciliation remains pending",
                    scopeKind, operation.getIdempotencyKey(), remoteTotal, requiredRemoteTotal);
            return false;
        }
        log.info("The {} refund operation {} is EXECUTED and the books' arithmetic alone passed — refreshing"
                + " the books through the live remote cumulative {} cents before the reconciled answer",
                scopeKind, operation.getIdempotencyKey(), remoteTotal);
        syncRemoteRefund(intent.getId(), remoteTotal);
        // re-read the row the sync just mutated (the caller's payment handle
        // is stale for the re-check)
        Payment refreshed = paymentRepository.findByPaymentIntentId(intent.getId()).orElse(null);
        if (refreshed == null) {
            return false;
        }
        return operation.getAmountCents() == null
                ? refreshed.getStatus() == PaymentStatus.REFUNDED
                : refreshed.getRefundedAmountCents()
                        >= operation.getBooksAtSubmitCents() + operation.getAmountCents();
    }

    private ScopedJournalRide rideScopedRefundJournal(Payment payment, PaymentIntent intent,
            String operationKey, Long amountCents, String scopeKind, boolean rejectFrozenAmountMismatch) {
        // read WITHOUT creating (the freeze-order rule): the record is
        // created only AFTER the cap validates the request below.
        PaymentRefundOperation operation = refundOperationJournal.findSubmitted(operationKey);
        if (operation != null) {
            if (rejectFrozenAmountMismatch
                    && !java.util.Objects.equals(operation.getAmountCents(), amountCents)) {
                throw new ConflictException("The " + scopeKind + "'s refund operation froze its amount at the first"
                        + " submission: " + operation.getAmountCents() + " cents (this request carries "
                        + amountCents + "). The operation's idempotency key replays the SAME remote refund"
                        + " — a different amount is a new decision to reject explicitly, never a"
                        + " re-submission under the same key");
            }
            if ("EXECUTED".equals(operation.getStatus())) {
                // the executed-proof: the operation's own EXECUTED record is
                // the only execution fact (the books' cumulative arithmetic
                // can be satisfied by an INDEPENDENT refund while this
                // operation never sent). The books-sync gate holds the
                // reconciled answer until the cumulative books reach the
                // submission baseline plus the frozen amount (the
                // full-refund shape reads its terminal REFUNDED state) — the
                // wait rides the deliberately NON-retryable
                // ConflictException, whose message prescribes the retry
                // vehicle that actually exists: the CALLER's fresh
                // re-invocation (a fresh transaction reading the synced
                // books).
                boolean booksSynced = operation.getAmountCents() == null
                        ? payment.getStatus() == PaymentStatus.REFUNDED
                        : payment.getRefundedAmountCents()
                                >= operation.getBooksAtSubmitCents() + operation.getAmountCents();
                // CodeRabbit round 12: when the arithmetic passes, the pass
                // itself is not proof THIS operation's money is in the books —
                // an INDEPENDENT event (a dashboard refund's charge.refunded)
                // can saturate the arithmetic alone. A channel-backed intent
                // therefore re-grounds the answer on the provider's LIVE
                // cumulative before the reconciled state returns: the books
                // refresh through the same readRemoteRefundTotalCents contract
                // round 10 added (never a re-submission; a null or missing
                // channel keeps the arithmetic's own verdict — the inert
                // deployment's books follow the webhook vehicle only).
                Boolean liveGrounding = refreshBooksThroughLiveRead(intent, operation, scopeKind);
                // CodeRabbit round 13 (the channel-backed gate): an ANSWERED
                // live read is the only authority that THIS operation's money
                // is in the books — the arithmetic's own pass (satisfiable by
                // an independent refund's saturation) no longer grounds the
                // gate while the provider can be consulted. A null live read
                // (no charge yet at the provider) or a missing channel keeps
                // the arithmetic's own verdict: the channel-less deployment's
                // books follow the webhook vehicle only, and a charge-less
                // intent has nothing refundable to ground on.
                boolean reconciled = liveGrounding != null ? liveGrounding : booksSynced;
                if (!reconciled) {
                    // CodeRabbit round 16: the two rejection causes prescribe
                    // different retry vehicles. An ANSWERED live read (FALSE)
                    // means the provider's own cumulative has not reached the
                    // required amount yet — the retry rides the provider's
                    // live total, never a webhook. The channel-less books wait
                    // (null — no channel or no psp intent id) is the only path
                    // that rides the webhook vehicle, so its message keeps the
                    // charge.refunded reference.
                    if (Boolean.FALSE.equals(liveGrounding)) {
                        throw new ConflictException("The " + scopeKind + "'s refund operation already EXECUTED at the"
                                + " provider (remote refund " + operation.getRemoteRefundId() + " recorded)"
                                + " but the live provider total has not reached the required amount yet —"
                                + " retry once a total that satisfies it is available");
                    }
                    throw new ConflictException("The " + scopeKind + "'s refund operation already EXECUTED at the"
                            + " provider (remote refund " + operation.getRemoteRefundId() + " recorded)"
                            + " but the local books await the charge.refunded sync — retry after the"
                            + " webhook lands");
                }
                log.info("{} refund operation {} already EXECUTED (remote refund {} recorded)"
                                + " — returning the reconciled state without re-applying the cap or"
                                + " re-submitting",
                        scopeKind, operationKey, operation.getRemoteRefundId());
                return new ScopedJournalRide(true, null);
            }
            // the freeze-reuse: an unexecuted retry re-submits with the
            // frozen amount, so the key's params never drift. A SUBMITTED
            // operation is NEVER re-submitted from the books' cumulative
            // alone — the refund-specific evidence is the webhook's identity
            // settle; until it lands, the cap checks below stay in force.
            amountCents = operation.getAmountCents();
        }
        // F-001 follow-up rounds 10-11 unioned into BOTH rides (the #828 x
        // main union seam, 2026-12-29): the refundability door sits HERE —
        // AFTER the existing-record block (the mismatch rejection and the
        // executed-reconciled answer — a fully-refunded payment IS the
        // synced terminal truth of an EXECUTED operation; refusing it first
        // would leave the dispute or the return forever unable to complete
        // its own resolution) and BEFORE the caps and the freeze: no durable
        // attempt is journaled on an un-captured payment, exactly the
        // round-10 protection — just ordered after the one answer that must
        // survive the door.
        requireRefundable(payment);
        // the cap validation runs BEFORE the freeze: the effective amount
        // must be refundable before any record is created.
        if (amountCents != null) {
            if (payment.getRefundedAmountCents() + amountCents > payment.getAmountCents()) {
                throw new ConflictException("Refund amount exceeds payment amount");
            }
            if (intent.getRefundedAmountCents() + amountCents > intent.getAmountCents()) {
                throw new ConflictException("Refund amount exceeds intent amount");
            }
        }
        if (operation == null) {
            // the first VALID submission freezes NOW — after the cap, in the
            // journal's own REQUIRES_NEW transaction (the freeze survives the
            // caller's rollback window by construction). A concurrent
            // different-amount submission may have won the INSERT between
            // the read and the create: the persisted row is the winner's
            // truth, and a mismatch is the same explicit freeze rejection.
            PaymentRefundOperation persisted = refundOperationJournal.ensureSubmitted(
                    operationKey, payment.getId(), amountCents, payment.getRefundedAmountCents());
            if (!java.util.Objects.equals(persisted.getAmountCents(), amountCents)) {
                throw new ConflictException("The " + scopeKind + "'s refund operation froze its amount at the first"
                        + " submission: " + persisted.getAmountCents() + " cents (this request carries "
                        + amountCents + "). The operation's idempotency key replays the SAME remote refund"
                        + " — a different amount is a new decision to reject explicitly, never a"
                        + " re-submission under the same key");
            }
            amountCents = persisted.getAmountCents();
        }
        return new ScopedJournalRide(false, amountCents);
    }

    /**
     * The identity settle shared by both webhook vehicles (CodeRabbit round 6):
     * charge.refunded's snapshot and the refund.* events' Refund object. Each
     * executed refund carrying an operation key settles the matching SUBMITTED
     * journal record — identity-matched (the key) and payment-matched, never
     * by the books' cumulative arithmetic. Keyless refunds (the dashboard)
     * and foreign payments are skipped.
     */
    void settleRefundOperationsVoid(UUID paymentIntentId, List<PspChannel.ExecutedRefund> executedRefunds) {
        // The void wrapper keeps the package's original no-op contract for the
        // charge.refunded settle (round 13: the unused-marker overload was
        // collapsed into the boolean form; its return is simply ignored).
        settleRefundOperations(paymentIntentId, executedRefunds);
    }

    /**
     * CodeRabbit round 10 on #828 (the refund.updated settle): the caller
     * must know whether THIS dispatch transitioned a journal record
     * SUBMITTED → EXECUTED — that transition is the moment the operation's
     * money is now provably at the provider while the local books may still
     * lag (the charge.refunded cumulative event can arrive later; Stripe
     * does not guarantee webhook delivery order — official docs). The
     * returned boolean drives the live remote-total fetch that syncs the
     * books BEFORE any reconciliation answer reads them.
     *
     * @return whether at least one identity matched THIS delivery's settle
     *         path — a SUBMITTED → EXECUTED transition OR an already-EXECUTED
     *         record's redelivery (round 11) — so the caller's live-read +
     *         books re-sync rides either vehicle; a foreign or keyless record
     *         settles nothing — false, exactly like the pre-round-10 no-op.
     */
    boolean settleRefundOperations(UUID paymentIntentId, List<PspChannel.ExecutedRefund> executedRefunds) {
        Payment payment = paymentRepository.findByPaymentIntentId(paymentIntentId).orElse(null);
        if (payment == null) {
            log.warn("executed refund identities for intent {} without a local payment row — nothing to settle",
                    paymentIntentId);
            return false;
        }
        boolean settledAny = false;
        for (PspChannel.ExecutedRefund executed : executedRefunds == null
                ? List.<PspChannel.ExecutedRefund>of() : executedRefunds) {
            if (executed.operationKey() == null) {
                continue; // a refund created outside this service's contract
            }
            PaymentRefundOperation operation = refundOperationJournal.findSubmitted(executed.operationKey());
            // CodeRabbit round 7: an already-EXECUTED record needs no
            // delegation — the skip keeps the call sites' contract explicit
            // instead of leaning on the journal's internal idempotence.
            // CodeRabbit round 11 (the redelivery-after-read-failure window):
            // an already-EXECUTED record whose identity matches THIS delivery
            // still reports true — markExecuted committed in its own
            // REQUIRES_NEW journal before a failing readRemoteRefundTotalCents
            // rolled the carrier back and deleted the inbox row, so the
            // redelivery is the one vehicle that can finally sync the books.
            // Reporting true drives the caller's live-read + books-sync; the
            // mark itself stays idempotent under the journal's own key.
            if (operation == null || !payment.getId().equals(operation.getPaymentId())) {
                continue;
            }
            if ("EXECUTED".equals(operation.getStatus())) {
                settledAny = true;
                log.debug("Webhook redelivers the executed identity of operation {} (remote refund {}) — the"
                        + " books re-sync rides the live read (the round-10 settle path)",
                        executed.operationKey(), executed.refundId());
                continue;
            }
            refundOperationJournal.markExecuted(executed.operationKey(), executed.refundId());
            settledAny = true;
            log.info("Webhook settled refund operation {} as EXECUTED (remote refund {}) — "
                            + "identity-matched through the refund's provider metadata",
                    executed.operationKey(), executed.refundId());
        }
        return settledAny;
    }

    /**
     * L19 — webhook-side refund sync ({@code charge.refunded}): sets the local
     * books to the remote cumulative actual. Idempotent: a redelivery that
     * carries no new state is a debug no-op instead of a state-machine
     * violation, so the provider's retry loop never traps on a synced event
     * (the dedup table covers identical event ids; this covers the same
     * SNAPSHOT arriving under a different event id).
     */
    void syncRemoteRefund(UUID paymentIntentId, long remoteRefundedTotalCents) {
        syncRemoteRefund(paymentIntentId, remoteRefundedTotalCents, List.of());
    }

    /**
     * CodeRabbit round 2 on #828 (major — data integrity): the full
     * charge.refunded contract. The books still sync to the remote cumulative
     * actual (the async safety net above), and the snapshot's refund
     * identities settle the journal — the refund-specific execution
     * evidence. A refund created through this service's contract carries the
     * operation's idempotency key as its provider metadata; when the webhook
     * — the only witness of the provider's own refund record — reports that
     * refund completed, the matching SUBMITTED operation is marked EXECUTED
     * with the remote refund's identity. This is a settlement by IDENTITY,
     * never by the books' cumulative arithmetic (an independent refund
     * advances the cumulative just as well while this operation never sent —
     * the guardian test pins that discipline on the re-completion path). It
     * closes the rollback-then-webhook window: the operation row stays
     * SUBMITTED across the carrier's rollback, and without this settle the
     * re-completion would reject itself on the common cap forever (the books
     * the webhook synced plus the frozen amount exceed the total) — now the
     * re-completion reads EXECUTED and returns the reconciled state.
     */
    void syncRemoteRefund(UUID paymentIntentId, long remoteRefundedTotalCents,
                          List<PspChannel.ExecutedRefund> executedRefunds) {
        PaymentIntent intent = getIntent(paymentIntentId);
        Payment payment = paymentRepository.findByPaymentIntentId(paymentIntentId).orElse(null);
        if (payment == null) {
            log.warn("charge.refunded for intent {} without a local payment row — nothing to sync",
                    paymentIntentId);
            return;
        }
        // The identity settle runs BEFORE the out-of-order books guard: a
        // stale cumulative snapshot still carries REAL refund identities, and
        // the journal's EXECUTED record is a fact about the provider, not
        // about the local books' ordering. The charge.refunded vehicle
        // already carries its own cumulative (this sync applies it below) —
        // the round-10 live fetch is the refund.updated vehicle's need,
        // never this one's.
        settleRefundOperationsVoid(paymentIntentId, executedRefunds);
        // CodeRabbit #249 round 1: Stripe does not guarantee webhook delivery
        // order (official docs), and amount_refunded only grows — a snapshot
        // BELOW the synced local totals is a stale, out-of-order event and is
        // ignored instead of regressing the books.
        if (remoteRefundedTotalCents < payment.getRefundedAmountCents()
                || remoteRefundedTotalCents < intent.getRefundedAmountCents()) {
            log.info("charge.refunded for intent {} carries an out-of-order snapshot ({} cents) below"
                            + " the synced totals (payment {} / intent {}) — ignored",
                    paymentIntentId, remoteRefundedTotalCents,
                    payment.getRefundedAmountCents(), intent.getRefundedAmountCents());
            return;
        }
        boolean fullRemote = remoteRefundedTotalCents >= payment.getAmountCents();
        boolean alreadySynced = payment.getRefundedAmountCents() == remoteRefundedTotalCents
                && intent.getRefundedAmountCents() == remoteRefundedTotalCents
                && payment.getStatus() == (fullRemote ? PaymentStatus.REFUNDED : PaymentStatus.PARTIALLY_REFUNDED);
        if (alreadySynced) {
            log.debug("charge.refunded for intent {} carries the already-synced total {} cents",
                    paymentIntentId, remoteRefundedTotalCents);
            return;
        }
        applyRemoteRefund(payment, intent, remoteRefundedTotalCents);
        paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), intent.getStatus().name()));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
        log.info("Synced remote refund state for intent {}: {} cents refunded (status {})",
                paymentIntentId, remoteRefundedTotalCents, payment.getStatus());
    }

    /**
     * S12 guard — booking cancellation's money half maps the intent's ACTUAL
     * state through {@link PaymentIntentStatus#TRANSITIONS} to its legal
     * outcome instead of assuming SUCCEEDED. Spring Modulith's Event
     * Publication Registry retries a listener that throws (official
     * reference: "In case the listener fails, the log entry stays untouched
     * so that retry mechanisms can be deployed"), so an illegal-transition
     * throw here (the pre-fix behavior: unconditional {@code markRefunded()})
     * was resubmitted daily forever with the intent stuck. Every state now
     * either transitions legally or completes as an idempotent no-op:
     * <ul>
     *   <li>SUCCEEDED / PARTIALLY_REFUNDED → REFUNDED — the only states where
     *       money moved, so the full refund (and its ledger debit event)
     *       applies;</li>
     *   <li>CREATED → CANCELLED — the booking died before any charge
     *       existed, so nothing is owed back;</li>
     *   <li>PROCESSING → FAILED — the in-flight charge is abandoned (the
     *       local books assume it never settles; a late PSP success hitting
     *       a terminal intent is the webhook side's declared gap, closed
     *       separately);</li>
     *   <li>FAILED / CANCELLED / REFUNDED → no-op — a redelivery must
     *       complete the publication instead of re-violating the machine.</li>
     * </ul>
     *
     * <p><b>R4 scoping (comprehensive-review-ar-fix plan §4/R4):</b> the
     * intent is resolved through the two STATUS-SCOPED deterministic
     * searches — the collectible attempt and the money-carrying attempt,
     * each latest by {@code (createdAt, id)} — never the pre-fix
     * unfiltered per-booking lookup that returned an arbitrary row once
     * several intents coexisted for one booking.</p>
 *
     * <p><b>R1 (Wave 2) — the money-remote half of the SUCCEEDED branch.</b>
     * The full refund of a remotely-charged intent now routes through the one
     * remote-refund contract ({@link #refundThroughChannel}): a PENDING remote
     * refund completes the listener cleanly (the {@code charge.refunded}
     * webhook finishes the books), while a CHANNEL FAILURE throws on purpose
     * — the local books must never say REFUNDED for money the provider has
     * not returned. That throw is not a state-machine violation (the S12
     * family above stays legal-or-noop); it is the honest signal that keeps
     * the publication incomplete, so the framework's own recovery owns the
     * retry: the {@code @Retry(name = "paymentProcessing")} wrapper first,
     * then the Event Publication Registry, then the runtime
     * {@code EventPublicationResubmission} sweep — the refund stays pending
     * and retryable until the channel heals, and the intent keeps its true
     * money state throughout.</p>     */
    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoRefundByBooking(UUID bookingId) {
        // R4 (comprehensive-review-ar-fix plan §4/R4): the booking's money
        // half is STATUS-SCOPED, never an unfiltered per-booking search —
        // the pre-fix findByBookingId returned an arbitrary row once the
        // defect let several intents coexist. Two scoped deterministic
        // searches (latest by (createdAt, id)) carry the S12 contract:
        // the COLLECTIBLE attempt (if any) is aborted where it stands,
        // and the COLLECTED attempt (if any) is refunded. Under the R4
        // invariant the two are mutually exclusive per booking; the
        // scoped searches stay individually idempotent for redeliveries.
        paymentIntentRepository
                .findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                        bookingId, PaymentIntentStatus.COLLECTIBLE)
                .ifPresent(intent -> {
                    switch (intent.getStatus()) {
                        case CREATED -> cancelUnpaid(intent);
                        case PROCESSING -> failInFlight(intent);
                        default ->
                                log.info("Auto-refund for booking {} skipped — collectible intent {}"
                                                + " already left the collectible states in {}",
                                        bookingId, intent.getId(), intent.getStatus());
                    }
                });
        paymentIntentRepository
                .findFirstByBookingIdAndStatusInOrderByCreatedAtDescIdDesc(
                        bookingId, PaymentIntentStatus.COLLECTED)
                .ifPresent(intent -> {
                    switch (intent.getStatus()) {
                        case SUCCEEDED, PARTIALLY_REFUNDED -> refundFully(intent);
                        case REFUNDED ->
                                log.info("Auto-refund for booking {} skipped — intent {} already"
                                                + " terminal in REFUNDED",
                                        bookingId, intent.getId());
                        default ->
                                log.info("Auto-refund for booking {} skipped — intent {} already terminal in {}",
                                        bookingId, intent.getId(), intent.getStatus());
                    }
                });
    }

    /**
     * Stage 6 (ADR-0002): the ORDER cancellation's money half — the
     * {@code autoRefundByBooking} twin verbatim, keyed by the order's ONE
     * intent (the V184 order_id UNIQUE constraint makes the single lookup the
     * whole truth): the collectible attempt is aborted where it stands,
     * the collected attempt is refunded in full — through the ONE refund
     * contract, no second refund path.
     */
    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoRefundByLoan(UUID loanId) {
        paymentIntentRepository.findByLoanId(loanId).ifPresent(intent -> {
            switch (intent.getStatus()) {
                case CREATED -> cancelUnpaid(intent);
                case PROCESSING -> failInFlight(intent);
                case SUCCEEDED, PARTIALLY_REFUNDED -> refundFully(intent);
                case REFUNDED ->
                        log.info("Auto-refund for loan {} skipped — intent {} already terminal in REFUNDED",
                                loanId, intent.getId());
                default ->
                        log.info("Auto-refund for loan {} skipped — intent {} already terminal in {}",
                                loanId, intent.getId(), intent.getStatus());
            }
        });
    }

    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoRefundByOrder(UUID orderId) {
        paymentIntentRepository.findByOrderId(orderId).ifPresent(intent -> {
            switch (intent.getStatus()) {
                case CREATED -> cancelUnpaid(intent);
                case PROCESSING -> failInFlight(intent);
                case SUCCEEDED, PARTIALLY_REFUNDED -> refundFully(intent);
                case REFUNDED -> log.info("Auto-refund for order {} skipped — intent {} already REFUNDED", orderId, intent.getId());
                default -> log.info("Auto-refund for order {} skipped — intent {} terminal in {}", orderId, intent.getId(), intent.getStatus());
            }
        });
    }

    @Observed(name = "payment.delivery.refund")
    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void autoRefundByDelivery(UUID deliveryRequestId) {
        paymentIntentRepository.findByDeliveryRequestId(deliveryRequestId).ifPresent(intent -> {
            switch (intent.getStatus()) {
                case CREATED -> cancelUnpaid(intent);
                case PROCESSING -> failInFlight(intent);
                case SUCCEEDED, PARTIALLY_REFUNDED -> refundFully(intent);
                case REFUNDED -> log.info("Delivery {} intent {} already REFUNDED", deliveryRequestId, intent.getId());
                default -> log.info("Delivery {} intent {} terminal in {}", deliveryRequestId, intent.getId(), intent.getStatus());
            }
        });
    }

    /**
     * R1 (Wave 2) — the ONE remote-refund contract every refund caller routes
     * through (the admin command and the booking-cancellation listener's full
     * refund — the measured defect was two behaviors for one financial
     * operation: the admin path created the remote refund while the listener
     * marked the local books REFUNDED without the provider ever paying anyone
     * back). The contract:
     * <ul>
     *   <li>intent not linked to a remote intent, or no channel bound ⇒
     *       {@link RemoteRefundOutcome#NO_CHANNEL} — the documented inert
     *       local path applies (internal/test money);</li>
     *   <li>remote refund created and PENDING ⇒
     *       {@link RemoteRefundOutcome#PENDING_AT_PROVIDER} — the local books
     *       await the {@code charge.refunded} webhook (the async safety net);
     *       a channel exception propagates to the caller's existing
     *       {@code @Retry(name = "paymentProcessing")} wrapper and, on the
     *       listener path, to Spring Modulith's Event Publication Registry —
     *       the refund stays pending and retryable, never falsely REFUNDED
     *       (the framework's own retry mechanisms own the recovery, including
     *       {@code EventPublicationResubmission} at runtime);</li>
     *   <li>remote refund SUCCEEDED ⇒
     *       {@link RemoteRefundOutcome#SYNCED} — the remote cumulative actual
     *       is applied to both rows (the provider's number is authoritative,
     *       roadmap L19 acceptance 3) and the caller persists + publishes.</li>
     * </ul>
     * Anything else from the provider is a loud conflict with no local state
     * change (CodeRabbit #249 round 1).
     */
    private RemoteRefundOutcome refundThroughChannel(Payment payment, PaymentIntent intent, Long amountCents,
                                                    StableRefundScope idempotencyScope) {
        PspChannel channel = pspChannel.getIfAvailable();
        if (channel == null || intent.getPspIntentId() == null) {
            return RemoteRefundOutcome.NO_CHANNEL;
        }
        // F-001 follow-up rounds 10-11 (the early-refund Major, the general
        // belt): refundThroughChannel carries the refundability door for
        // EVERY path — the dispute branch owns its own door (ordered after
        // the executed-reconciled answer, before the freeze), and every
        // other caller (the admin/return paths and refundFully's listeners)
        // is guarded HERE, before any journaling or provider call. The
        // auto-refund listeners only ever refund captured intents (the S12
        // cancellation map refunds SUCCEEDED/PARTIALLY_REFUNDED; the
        // abandonment pays after payment_intent.succeeded), so this guard
        // never trips on their paths; it exists so the door is impossible to
        // bypass, never to change the listeners' behavior.
        requireRefundable(payment);
        String idempotencyKey = idempotencyScope != null
                ? idempotencyScope.idempotencyKey(payment.getId(), amountCents)
                : refundIdempotencyKey(
                        payment.getId(), payment.getRefundedAmountCents(), amountCents);
        // The #828 x main union seam (2026-12-29): the dispute and return
        // scopes ALREADY froze their journal record through their rides in
        // refundPayment (the exactly-once freeze contract their tests pin —
        // the ride is the freeze owner for every ride-covered scope). The
        // belt's find-or-create below serves every OTHER caller only; for
        // the ride-covered kinds it would be a redundant second INSERT
        // attempt on the same key.
        boolean scopeFrozeThroughItsRide = idempotencyScope != null
                && ("dispute".equals(idempotencyScope.kind())
                        || "return".equals(idempotencyScope.kind()));
        // F-001 follow-up (CodeRabbit round 8, the partial-failure Major),
        // unioned with #828's rides (2026-12-29): the durable ATTEMPT record
        // — committed in its own REQUIRES_NEW transaction BEFORE the provider
        // call, so it survives the rollback window where the remote refund
        // executed while every local write (the intent marks, the books)
        // died. The dispute and return scopes already froze their rows
        // through their rides in refundPayment (the exactly-once freeze
        // contract — the ride is the freeze owner for every ride-covered
        // scope); every OTHER caller records the same durable attempt HERE.
        // The fulfillment gate's locked captured-read
        // (isOrderPaymentCapturedForUpdate) consults this journal: while any
        // attempt's refund is NOT reflected in the local books — pending at
        // the provider, executed remotely but rolled back locally — the gate
        // keeps answering "not captured" (fail-closed until the
        // charge.refunded sync or a retried submission lands the truth).
        if (!scopeFrozeThroughItsRide) {
            refundOperationJournal.ensureSubmitted(idempotencyKey, payment.getId(), amountCents,
                    payment.getRefundedAmountCents());
        }
        PspChannel.RemoteRefund remote = channel.createRemoteRefund(
                intent.getPspIntentId(), amountCents, idempotencyKey);
        if ("pending".equals(remote.status())) {
            log.info("Remote refund {} for payment {} is pending at the provider — local books"
                            + " await the charge.refunded webhook (nothing refunded yet: {} cents)",
                    remote.refundId(), payment.getId(), remote.refundedTotalCents());
            return RemoteRefundOutcome.PENDING_AT_PROVIDER;
        }
        if (!"succeeded".equals(remote.status())) {
            // F-001 follow-up round 11 (CodeRabbit, the non-final-status
            // Major): only the provider's TERMINAL failure statuses are a
            // definitive rejection — failed and canceled (the money will
            // never move under this key). Any OTHER named status —
            // requires_action above all, or any status this channel version
            // does not know — is NOT final: the provider may still complete
            // the refund later (requires_action resolves into a real refund
            // once the action lands), so the attempt row stays SUBMITTED
            // and the fulfillment gate keeps refusing until the
            // charge.refunded sync or a retried submission settles the
            // truth. Recording a non-final status as REJECTED would hand
            // the stale free pass to a refund that later completes — the
            // exact inversion of the fail-closed posture.
            if ("failed".equals(remote.status()) || "canceled".equals(remote.status())) {
                refundOperationJournal.markRejected(idempotencyKey);
            }
            throw new ConflictException("Remote refund " + remote.refundId() + " for payment "
                    + payment.getId() + " returned status '" + remote.status()
                    + "' — no local refund state changed");
        }
        applyRemoteRefund(payment, intent, remote.refundedTotalCents());
        // The journal's EXECUTED record — the durable local identity of the
        // remote refund, outliving the provider's 24-hour idempotency-record
        // retention (its own transaction commits it even if this caller's
        // transaction rolls back afterwards). CodeRabbit round 8: widened
        // from the dispute scope to EVERY scope — the attempt journal is the
        // fulfillment gate's second truth, and the remote refund's identity
        // is not dispute-specific.
        refundOperationJournal.markExecuted(idempotencyKey, remote.refundId());
        return RemoteRefundOutcome.SYNCED;
    }

    /** The one contract's outcomes — see {@link #refundThroughChannel}. */
    private enum RemoteRefundOutcome {
        NO_CHANNEL,
        PENDING_AT_PROVIDER,
        SYNCED
    }

    /**
     * F-001 follow-up round 10 (CodeRabbit, the early-refund Major): the
     * refundable family — the states after capture and before terminal.
     * COMPLETED (the capture landed, nothing refunded yet) and
     * PARTIALLY_REFUNDED (captured, partially refunded — the RMA partial
     * and dispute-amount refunds ride this state). PENDING is pre-capture
     * (a refund requested between processIntent and the capture — nothing
     * to refund at the provider); FAILED never captured; REFUNDED is
     * already fully refunded (the listener maps' own no-op contract). A
     * refusal here journals nothing and calls no provider — the honest
     * "not refundable" before any durable attempt exists.
     */
    private static void requireRefundable(Payment payment) {
        if (payment.getStatus() != PaymentStatus.COMPLETED
                && payment.getStatus() != PaymentStatus.PARTIALLY_REFUNDED) {
            throw new ConflictException("The payment " + payment.getId() + " is not refundable (status "
                    + payment.getStatus() + ") — nothing captured to refund at the provider");
        }
    }

    private void refundFully(PaymentIntent intent) {
        // the auto-refund listeners' full refund: single-shot per listener
        // delivery (the registry's resubmission carries the SAME event), the
        // state-derived key is the documented shape for these edges
        refundFully(intent, null);
    }

    /**
     * Row 15's carrier: the same ONE full-refund contract with a STABLE
     * operation scope when the refund is an OPERATION that must replay
     * identically across every recovery resubmission (the abandonment's
     * own refund — one abandoned intent, one remote refund, forever).
     */
    private void refundFully(PaymentIntent intent, StableRefundScope idempotencyScope) {
        Payment payment = paymentRepository.findByPaymentIntentId(intent.getId()).orElse(null);
        if (payment == null) {
            // Never charged through settlement — nothing remote to coordinate;
            // the intent-level terminal mark is the honest state.
            intent.markRefunded();
            paymentIntentRepository.save(intent);
            eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), "REFUNDED"));
            eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
            log.info("Auto-refund completed for intent {} (full refund — no payment row to coordinate)",
                    intent.getId());
            return;
        }
        RemoteRefundOutcome outcome = refundThroughChannel(payment, intent, null, idempotencyScope);
        switch (outcome) {
            case SYNCED -> {
                paymentIntentRepository.save(intent);
                eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), intent.getStatus().name()));
                eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
                log.info("Auto-refund completed for intent {} — remote cumulative applied",
                        intent.getId());
            }
            case PENDING_AT_PROVIDER -> log.info(
                    "Auto-refund for intent {} created a PENDING remote refund — local books await the"
                            + " charge.refunded webhook (the async safety net); the listener completes cleanly",
                    intent.getId());
            case NO_CHANNEL -> {
                // The documented inert local path — byte-compatible with the
                // pre-R1 behavior for money that never left the house.
                intent.markRefunded();
                payment.markRefunded();
                paymentIntentRepository.save(intent);
                paymentRepository.save(payment);
                eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), "REFUNDED"));
                eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
                log.info("Auto-refund completed for intent {} (full refund — inert local path)", intent.getId());
            }
        }
    }

    private void cancelUnpaid(PaymentIntent intent) {
        intent.cancel();
        paymentIntentRepository.save(intent);
        eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), "CANCELLED"));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
        log.info("Auto-refund resolved intent {} as CANCELLED — the booking died before any charge existed",
                intent.getId());
    }

    /**
     * Row 15 (agent findings 2026-10-26T11:43 export) — the abandonment's
     * own record, NOT a terminal failure: a domain cancellation hit an
     * in-flight payment and decided "this money returns to the buyer";
     * the remote capture may still win the race. The intent lands
     * CANCELLATION_PENDING (the payment row stays PENDING — the remote
     * outcome owns its terminal state), a NEW attempt stays blocked until
     * the race resolves, and the provider's own events close the loop:
     * payment_intent.succeeded settles the books and pays the abandonment's
     * ONE durable idempotent refund back ({@link #refundAbandonedCapture});
     * payment_intent.payment_failed / canceled / expired resolve it to
     * FAILED (no money moved — the settlement's fail edge and
     * {@link #resolveAbandonment} respectively).
     *
     * <p>The pre-fix shape terminally FAILED the local pair with no remote
     * coordination: a capture that won the race answered the settlement's
     * state guard with ConflictException forever (the provider's own retry
     * loop re-delivered the lost transition), and the buyer's captured
     * money never settled locally nor returned — W7/G7's law stays intact
     * for ORGANIC failures; the abandonment is a DIFFERENT fact with its
     * own state and its own recovery.</p>
     */
    private void failInFlight(PaymentIntent intent) {
        intent.markCancellationPending();
        paymentIntentRepository.save(intent);
        // the payment row keeps PENDING — its terminal state follows the
        // remote truth (succeeded -> COMPLETED via the settlement; failed/
        // canceled/expired -> FAILED via the same edges)
        eventPublisher.publishEvent(new PaymentStateChangedEvent(intent.getId(), "CANCELLATION_PENDING"));
        eventPublisher.publishEvent(new CacheInvalidationRequested(Set.of("paymentIntents"), intent.getId()));
        log.info("Auto-refund recorded intent {} as CANCELLATION_PENDING — the in-flight charge was"
                + " abandoned at cancellation; the remote race (capture vs. its own failure) resolves it",
                intent.getId());
    }

    /**
     * Row 15 — the abandonment's recovery edge: a capture that WON the race
     * settled the books through the settlement ({@code confirm} published
     * {@link PaymentAbandonmentCapturedEvent} after committing SUCCEEDED),
     * and the cancellation's own decision — "this money returns to the
     * buyer" — executes here through the ONE refund contract. DURABLE (the
     * Modulith Event Publication Registry resubmits after a crash) and
     * IDEMPOTENT three ways: the REFUNDED no-op read, the
     * abandonment-scoped PSP idempotency key (every resubmission replays
     * the SAME remote refund), and the full-refund amount that never
     * depends on refunded-so-far state.
     */
    @Observed(name = "payment.abandonment.refund")
    @Retry(name = "paymentProcessing")
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void refundAbandonedCapture(UUID paymentIntentId) {
        PaymentIntent intent = paymentIntentRepository.findById(paymentIntentId)
                .orElseThrow(() -> new ResourceNotFoundException("Payment intent not found: " + paymentIntentId));
        if (intent.getStatus() == PaymentIntentStatus.REFUNDED) {
            // the idempotent no-op read: the abandonment's refund already
            // executed in FULL (a registry resubmission, an operator's
            // manual refund, or the webhook sync raced ahead) — replaying
            // is a read, never a second payment. PARTIALLY_REFUNDED is
            // deliberately NOT part of this read (the review round's
            // outside-diff Major, 2026-10-29): a partial refund from any
            // other path leaves captured money with the house, and the
            // sibling cancellation edges (SUCCEEDED, PARTIALLY_REFUNDED
            // -> refundFully) complete the buyer's recovery — the
            // abandonment's own decision ("this money returns to the
            // buyer") now completes it too: refundFully's null amount
            // returns exactly the REMAINDER under the same
            // abandonment-scoped key, and the remote cumulative owns the
            // terminal state.
            log.info("Abandonment refund for intent {} is already {} — the resubmission is a no-op read",
                    paymentIntentId, intent.getStatus());
            return;
        }
        refundFully(intent, StableRefundScope.forAbandonment(intent.getId()));
    }

    private PaymentSummary toPaymentSummary(PaymentIntent paymentIntent) {
        return new PaymentSummary(
                paymentIntent.getId(),
                paymentIntent.getBookingId(),
                paymentIntent.getAdCampaignId(),
                paymentIntent.getOrderId(),
                paymentIntent.getLoanId(),
                paymentIntent.getConsumerId(),
                paymentIntent.getAmountCents(),
                paymentIntent.getCurrency(),
                paymentIntent.getOrigin(),
                paymentIntent.getStatus().name(),
                paymentIntent.getRefundedAmountCents(),
                paymentIntent.getCommissionRate(),
                paymentIntent.getPspIntentId(),
                paymentIntent.getCreatedAt(),
                paymentIntent.getUpdatedAt()
        );
    }

    private void verifyConsumerOwnership(PaymentIntent intent, Authentication authentication) {
        if (currentUserProvider.isAdmin(authentication)) {
            return;
        }
        UUID currentUserId = currentUserProvider.getCurrentUserId(authentication);
        if (!intent.getConsumerId().equals(currentUserId)) {
            throw new AccessDeniedException("You do not own this payment intent");
        }
    }

    private PspChannel requireChannel() {
        PspChannel channel = pspChannel.getIfAvailable();
        if (channel == null) {
            throw new ServiceUnavailableException(
                    "Real payment channel is not configured. Set PAYMENTS_STRIPE_API_KEY and "
                            + "PAYMENTS_STRIPE_WEBHOOK_SECRET to enable the PSP channel.");
        }
        return channel;
    }
}
