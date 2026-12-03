package com.marketplace.shared.api;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PaymentIntentLookupPort {

    Optional<PaymentIntentDetails> findById(UUID paymentIntentId);

    /**
     * The V229 reconciliation's batch read (CodeRabbit round 1 on #630,
     * verified real — the per-leg findById N+1 over a historical window):
     * resolves the whole window's quote-borne intents in ONE repository
     * round trip. Absent ids are simply missing from the result — the
     * caller's own absent-intent semantics apply per leg.
     */
    List<PaymentIntentDetails> findAllById(Collection<UUID> paymentIntentIds);

    /**
     * Agent findings 2026-10-26T13:11 export, row 41: the checkout
     * delivery leg's PAYMENT PROOF. A dispatch-ready platform-delivery
     * leg requires verified payment for the order's frozen payable — a
     * seller's bare confirmation never proves the money moved. The
     * answer is the payments module's own state vocabulary decision:
     * the settled family (SUCCEEDED, or the refunded family that
     * implies the money landed at least once) — exactly the family the
     * order auto-refund edge treats as collected. Absent intent or any
     * unsettled state answers false: the honest "not yet verified",
     * never an exception (the FeatureGatePort's absent-row law).
     */
    boolean isOrderPayableSettled(UUID orderId);

    /**
     * F-001 (adversarial review 2026-12-01): the merchant fulfillment
     * edge's PAYMENT PROOF — distinct from {@link #isOrderPayableSettled}.
     * The delivery leg's settled family deliberately includes the refunded
     * states (the money landed at least once), but a seller's completion
     * lever must not ship goods after a full refund: only the CURRENT
     * SUCCEEDED state proves the buyer's money is captured right now.
     * Absent intent or any other state answers false — the honest "not
     * yet captured", never an exception (the absent-row law).
     */
    boolean isOrderPaymentCaptured(UUID orderId);

    /**
     * F-001 follow-up (CodeRabbit full review, Major): the captured fact read
     * under the intent row's PESSIMISTIC_WRITE lock — the fulfillment edge's
     * serialized read. A concurrent refund (the RMA completion path's intent
     * UPDATE takes the same row lock) serializes against this read: the
     * refund commits first → this read answers the refunded (not-captured)
     * truth and fulfillment refuses; the fulfillment commits first → the
     * refund waits and lands on the FULFILLED order (the legitimate
     * fulfill-then-RMA flow). The plain {@link #isOrderPaymentCaptured} stays
     * for the business gates that are not money-critical races (the
     * intent-request door — the engine's own creation guard and the V184
     * unique index back that edge).
     */
    boolean isOrderPaymentCapturedForUpdate(UUID orderId);
}
