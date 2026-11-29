package com.emall.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

class LocalWriteTransactionTest {
    @Test
    void boundsDurationAndCountsCommitAndRollbackSeparately() {
        var manager = mock(PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        when(manager.getTransaction(any())).thenAnswer(call -> {
            assertThat(call.getArgument(0, TransactionDefinition.class).getTimeout()).isEqualTo(5);
            return status;
        });
        var registry = new SimpleMeterRegistry();
        try {
            var tx = LocalWriteTransaction.forStorage("jdbc", manager, registry, "inventory", 5);
            assertThat(tx.execute(() -> 17)).isEqualTo(17);
            assertThatThrownBy(() -> tx.execute(() -> {
                throw new IllegalStateException("rollback");
            })).hasMessage("rollback");
            verify(manager).commit(status);
            verify(manager).rollback(status);
            for (String outcome : java.util.List.of("committed", "failed")) {
                assertThat(registry.get(LocalWriteTransaction.METRIC).tags("component", "inventory", "outcome", outcome)
                        .timer().count()).isOne();
            }
        } finally {
            registry.close();
        }
    }

    @Test
    void missingTransactionManagerCannotSilentlyDisableJdbcAtomicity() {
        assertThat(LocalWriteTransaction.forStorage("memory", null, null, "inventory", 5)).isNull();
        assertThatThrownBy(() -> LocalWriteTransaction.forStorage("jdbc", null, null, "inventory", 5))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> LocalWriteTransaction.forStorage("jdbc", mock(PlatformTransactionManager.class), null,
                "payment", 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
