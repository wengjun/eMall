package com.emall.payment.service;

import com.emall.common.persistence.LocalWriteTransaction;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Component
final class PaymentTransactions {
    private final LocalWriteTransaction write;

    PaymentTransactions(@Nullable PlatformTransactionManager manager, @Nullable MeterRegistry metrics,
            @Value("${emall.payment.local-transaction-timeout-seconds:5}") int seconds,
            @Value("${emall.storage:jdbc}") String storage) {
        write = LocalWriteTransaction.forStorage(storage, manager, metrics, "payment", seconds);
    }

    static PaymentTransactions inMemory() {
        return new PaymentTransactions(null, null, 5, "memory");
    }

    <T> T execute(Supplier<T> action) {
        return write == null ? action.get() : write.execute(action);
    }

    static void requireDetached() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("payment orchestration must run outside a database transaction");
        }
    }
}
