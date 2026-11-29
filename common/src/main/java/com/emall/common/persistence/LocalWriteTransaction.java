package com.emall.common.persistence;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

public final class LocalWriteTransaction {
    public static final String METRIC = "emall_local_write_transaction_duration";
    private final TransactionTemplate template;
    private final Timer committed;
    private final Timer failed;

    public static LocalWriteTransaction forStorage(String storage, PlatformTransactionManager manager,
            MeterRegistry metrics, String component, int seconds) {
        if ("memory".equals(storage)) {
            return null;
        }
        if (!"jdbc".equals(storage) || manager == null) {
            throw new IllegalStateException("JDBC writes require a transaction manager");
        }
        return new LocalWriteTransaction(manager, metrics, component, seconds);
    }

    public LocalWriteTransaction(PlatformTransactionManager manager, MeterRegistry metrics, String component,
            int seconds) {
        if (seconds < 1 || seconds > 30) {
            throw new IllegalArgumentException("local transaction timeout must be between 1 and 30 seconds");
        }
        template = new TransactionTemplate(Objects.requireNonNull(manager));
        template.setTimeout(seconds);
        committed = timer(metrics, component, "committed");
        failed = timer(metrics, component, "failed");
    }

    public <T> T execute(Supplier<T> action) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("a bounded local write cannot join an ambient transaction");
        }
        long start = System.nanoTime();
        Timer result = failed;
        try {
            T value = template.execute(status -> action.get());
            result = committed;
            return value;
        } finally {
            if (result != null) {
                result.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
            }
        }
    }

    private static Timer timer(MeterRegistry metrics, String component, String outcome) {
        return metrics == null
                ? null
                : Timer.builder(METRIC).tags("component", component, "outcome", outcome)
                        .description("Business transaction duration including connection acquisition and completion")
                        .serviceLevelObjectives(Duration.ofMillis(100), Duration.ofMillis(500), Duration.ofSeconds(2),
                                Duration.ofSeconds(5), Duration.ofSeconds(30))
                        .register(metrics);
    }
}
