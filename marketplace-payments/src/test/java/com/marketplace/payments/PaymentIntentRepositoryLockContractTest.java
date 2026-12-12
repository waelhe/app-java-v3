package com.marketplace.payments;

import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.Test;
import org.springframework.data.jpa.repository.Lock;

import java.lang.reflect.Method;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * F-001 follow-up round 8 (CodeRabbit's concurrency-test nitpick): the
 * deterministic regression guard for the lock contract, promised in the
 * review reply. The InOrder tests freeze the ORDER of the locked loads
 * (the locked read precedes the provider call), but deleting the
 * {@code @Lock} annotation from either repository query would leave those
 * tests green while the serialization the fulfillment gate rides
 * evaporates silently — exactly the regression the nitpick feared. This
 * reflection guard fails the moment either locked reader loses its
 * {@code PESSIMISTIC_WRITE}: cheap, deterministic, no timing sensitivity,
 * and the annotation itself is the contract (Spring Data JPA —
 * Transactions/Locking: the lock mode travels with the repository method,
 * translated to {@code SELECT ... FOR UPDATE} on PostgreSQL).
 */
class PaymentIntentRepositoryLockContractTest {

    @Test
    void bothLockedReadersCarryThePessimisticWriteLock() throws Exception {
        Method byOrderId = PaymentIntentRepository.class
                .getMethod("findByOrderIdForUpdate", UUID.class);
        Lock orderIdLock = assertPessimisticWrite(byOrderId);

        Method byId = PaymentIntentRepository.class
                .getMethod("findByIdForUpdate", UUID.class);
        Lock byIdLock = assertPessimisticWrite(byId);

        // the documented contract: the same lock mode on both serialization
        // halves — the fulfillment gate's locked captured-read and the
        // refund's own locked load before the provider call
        assertEquals(LockModeType.PESSIMISTIC_WRITE, orderIdLock.value());
        assertEquals(LockModeType.PESSIMISTIC_WRITE, byIdLock.value());
    }

    private static Lock assertPessimisticWrite(Method method) {
        Lock lock = method.getAnnotation(Lock.class);
        assertNotNull(lock,
                method.getName() + " must carry @Lock — the serialization the fulfillment gate and the"
                        + " refund's provider-call window both ride; deleting the annotation silently"
                        + " re-opens the goods-on-refunded-money race");
        return lock;
    }
}
