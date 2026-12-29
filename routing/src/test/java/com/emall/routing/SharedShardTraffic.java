package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.ShardWriteFencedException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import org.awaitility.Awaitility;

// Both writers deliberately retain their original connection across the directory switch.
final class SharedShardTraffic implements AutoCloseable {
    private final ExecutorService pool = Executors.newFixedThreadPool(3);
    private final AtomicInteger sourceWrites = new AtomicInteger();
    private final AtomicInteger targetWrites = new AtomicInteger();
    private final AtomicInteger sourceFenced = new AtomicInteger();
    private final AtomicInteger targetFenced = new AtomicInteger();
    private final AtomicInteger reads = new AtomicInteger();
    private final List<Future<Void>> tasks;
    private volatile boolean stopped;

    SharedShardTraffic(DataSource source, DataSource target, BooleanSupplier onTarget) {
        tasks = List.of(pool.submit(() -> write(source, "items", sourceWrites, sourceFenced)),
                pool.submit(() -> write(target, "goods", targetWrites, targetFenced)),
                pool.submit(() -> read(source, target, onTarget)));
    }

    private Void write(DataSource db, String table, AtomicInteger applied, AtomicInteger fenced) throws Exception {
        try (var connection = db.getConnection();
                var increment = connection.prepareStatement("UPDATE " + table + " SET qty=qty+1 WHERE sku_id=8")) {
            while (!stopped) {
                try {
                    assertThat(increment.executeUpdate()).isOne();
                    applied.incrementAndGet();
                } catch (SQLException failure) {
                    if (!ShardWriteFencedException.isDatabaseFence(failure)) {
                        throw failure;
                    }
                    fenced.incrementAndGet();
                }
                Thread.sleep(10);
            }
        }
        return null;
    }

    private Void read(DataSource source, DataSource target, BooleanSupplier onTarget) throws Exception {
        try (var left = source.getConnection();
                var right = target.getConnection();
                var old = left.prepareStatement("SELECT qty FROM items WHERE sku_id=8");
                var next = right.prepareStatement("SELECT qty FROM goods WHERE sku_id=8")) {
            int last = 0;
            int unverified = 0;
            while (!stopped) {
                boolean useTarget;
                try {
                    useTarget = onTarget.getAsBoolean();
                    unverified = 0;
                } catch (BusinessException unavailable) {
                    // The directory can advance between the mapping and witness reads. Never guess
                    // the owner.
                    if (unavailable.errorCode() != ErrorCode.DOWNSTREAM_UNAVAILABLE || ++unverified > 50) {
                        throw unavailable;
                    }
                    Thread.sleep(20);
                    continue;
                }
                try (var row = (useTarget ? next : old).executeQuery()) {
                    assertThat(row.next()).isTrue();
                    int current = row.getInt(1);
                    assertThat(current).isGreaterThanOrEqualTo(last);
                    last = current;
                    reads.incrementAndGet();
                }
                Thread.sleep(10);
            }
        }
        return null;
    }

    void awaitActivity(boolean sourceWritable, boolean targetWritable) {
        var left = sourceWritable ? sourceWrites : sourceFenced;
        var right = targetWritable ? targetWrites : targetFenced;
        int previousLeft = left.get();
        int previousRight = right.get();
        int previousReads = reads.get();
        Awaitility.await().atMost(Duration.ofSeconds(10)).until(() -> {
            for (var task : tasks) {
                if (task.isDone()) {
                    task.get();
                    throw new AssertionError("Traffic stopped early");
                }
            }
            return left.get() >= previousLeft + 3 && right.get() >= previousRight + 3
                    && reads.get() >= previousReads + 3;
        });
    }

    int totalWrites() {
        return sourceWrites.get() + targetWrites.get();
    }

    @Override
    public void close() throws Exception {
        stopped = true;
        pool.shutdown();
        try {
            for (var task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
