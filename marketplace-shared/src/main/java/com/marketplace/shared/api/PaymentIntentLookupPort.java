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
     * F-002 + the CodeRabbit review's TOCTOU Major: the settled fact read
     * under the intent row's PESSIMISTIC_WRITE lock — the unpaid-order
     * sweep's serialized re-read. The sweep's own edge
     * ({@code OrdersService.cancelUnpaidForSweep}) holds the ORDER row lock
     * and then reads THIS fact: a payment settlement landing between the
     * sweep's unlocked pre-read and the cancellation serializes on the
     * SAME intent row lock here — the settlement commits first → this read
     * answers the settled truth → the cancellation refuses (a paid order is
     * never swept); the cancellation commits first → the settlement's
     * intent UPDATE waits and lands on the CANCELLED order (the
     * pre-existing late-capture flow the cancellation listener settles).
     * The settled family is the plain {@link #isOrderPayableSettled}
     * family verbatim — only the lock differs.
     */
    boolean isOrderPayableSettledForUpdate(UUID orderId);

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
     *
     * <p>F-001 follow-up round 8 (the partial-failure Major): the lock
     * serializes against the refund's TRANSACTION, but a SUCCEEDED row can
     * still be a rollback artifact — the remote refund executed at the
     * provider, then the refund's local transaction died and unwrote every
     * local mark. The answer therefore consults the payments module's
     * durable attempt journal too (every scope's refund is recorded in its
     * own REQUIRES_NEW transaction BEFORE the provider call): while any
     * recorded attempt's refund is not reflected in the local books —
     * pending at the provider, or executed remotely but rolled back
     * locally — the money's fate is unsettled and this read answers false
     * (fail-closed until the charge.refunded sync or a retried submission
     * lands the truth). Refunding a fulfilled order stays legal — this
     * read is only the fulfill edge's answer, never a refund veto.</p>
     *
     * <p>Round 9 (the definitive-rejection refinement): an attempt the
     * provider DEFINITIVELY rejected (a named non-success answer) is the
     * reconciliation's negative resolution — the money never moved and
     * never will under that key — so it never keeps a paid order blocked;
     * only pending/unknown-fate attempts and executed-but-unreflected ones
     * do. A connection-level exception stays SUBMITTED (unknown fate) —
     * the reviewer's prescribed asymmetry.</p>
     */
    boolean isOrderPaymentCapturedForUpdate(UUID orderId);
}
