package com.marketplace.payments;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * The dispute-refund operation journal's persistence (V292).
 *
 * <p><b>Public by contract (CI round 2, measured 2026-10-28):</b> Spring
 * Data repository interfaces MUST be public — the repository proxy is a
 * JDK dynamic proxy, and {@code Proxy.newProxyInstance} refuses a
 * non-public interface ("non-public interface is not defined by the given
 * loader" — the full-integration boot failure on head 67f2249: the whole
 * context died at {@code paymentRefundOperationRepository} creation).
 * The house shape is public on every other repository interface
 * ({@code PaymentRepository}, {@code PaymentIntentRepository}).</p>
 */
public interface PaymentRefundOperationRepository extends JpaRepository<PaymentRefundOperation, String> {

    /**
     * F-001 follow-up (CodeRabbit round 8 Major — the partial-failure window):
     * every refund attempt recorded for a payment — the fulfillment gate's
     * second truth. The rows are born in their own REQUIRES_NEW transaction
     * BEFORE the provider call, so a rollback of the refund's own transaction
     * cannot unwrite them; the gate reads them under the intent row's
     * PESSIMISTIC_WRITE lock, where the serialization (the refund's outer
     * transaction ends before the gate's locked read answers) guarantees the
     * committed journal state is what the gate observes.
     */
    List<PaymentRefundOperation> findByPaymentIdIn(Collection<UUID> paymentIds);
}
