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
}
