package com.emall.common.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;

class SnowflakeIdGeneratorTest {
    private static final long TEST_TIME = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();

    @Test
    void newClusterSpreadsActualSparseWorkerIdsAcrossDatabases() {
        var routing = new com.emall.common.sharding.ShardRoutingProperties();
        routing.setKeyHash(com.emall.common.sharding.ShardRoutingProperties.KeyHash.MIX64_V2);
        int[] counts = new int[8];
        for (int worker = 0; worker < 8; worker++) {
            var time = new java.util.concurrent.atomic.AtomicLong(TEST_TIME);
            var ids = new SnowflakeIdGenerator(worker, WorkerIdLease.permanent(worker), time::incrementAndGet, 0);
            for (int i = 0; i < 4096; i++) {
                counts[routing.virtualShard(ids.nextId()) % counts.length]++;
            }
        }
        for (int count : counts) {
            assertThat(count).isBetween(3600, 4600);
        }
    }

    @Test
    void generatesUniqueIdsAcrossTwentyConcurrentWorkers() throws Exception {
        int workers = 20;
        int idsPerWorker = 2_000;
        Set<Long> ids = ConcurrentHashMap.newKeySet(workers * idsPerWorker);
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) {
                SnowflakeIdGenerator generator =
                        new SnowflakeIdGenerator(worker, WorkerIdLease.permanent(worker), () -> TEST_TIME, 0L);
                futures.add(executor.submit(() -> {
                    for (int index = 0; index < idsPerWorker; index++) {
                        ids.add(generator.nextId());
                    }
                }));
            }
            for (Future<?> future : futures) {
                future.get();
            }
        } finally {
            executor.shutdownNow();
        }

        assertThat(ids).hasSize(workers * idsPerWorker);
    }

    @Test
    void stopsIssuingIdsImmediatelyAfterLeaseExpires() {
        AtomicBoolean valid = new AtomicBoolean(true);
        WorkerIdLease lease = new WorkerIdLease() {
            @Override
            public long workerId() {
                return 7;
            }

            @Override
            public void assertValid() {
                if (!valid.get()) {
                    throw new IllegalStateException("lease expired");
                }
            }
        };
        SnowflakeIdGenerator generator = new SnowflakeIdGenerator(7, lease, () -> TEST_TIME, 0L);

        generator.nextId();
        valid.set(false);

        assertThatThrownBy(generator::nextId).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("lease expired");
    }

    @Test
    void sequenceOverflowMustRecheckTheLeaseWithoutReusingASequenceAfterRejection() {
        var calls = new AtomicInteger();
        var clock = new java.util.concurrent.atomic.AtomicLong(TEST_TIME);
        WorkerIdLease lease = new WorkerIdLease() {
            public long workerId() {
                return 7;
            }

            public void assertValid() {
            }

            public void assertValidAt(long timestamp) {
                if (timestamp == TEST_TIME + 1) {
                    throw new IllegalStateException("new millisecond is not leased");
                }
            }
        };
        var generator = new SnowflakeIdGenerator(7, lease,
                () -> calls.incrementAndGet() == 4098 ? TEST_TIME + 1 : clock.get(), 0);
        long first = generator.nextId();
        for (int i = 1; i < 4096; i++) {
            assertThat(generator.nextId()).isEqualTo(first + i);
        }
        assertThatThrownBy(generator::nextId).hasMessageContaining("not leased");
        clock.set(TEST_TIME + 2);
        assertThat(generator.nextId()).isEqualTo(first + (2L << 22));
    }

    @Test
    void failsClosedWhenClockRollbackExceedsConfiguredBudget() {
        AtomicInteger call = new AtomicInteger();
        LongSupplier clock = () -> call.getAndIncrement() == 0 ? TEST_TIME + 10 : TEST_TIME;
        SnowflakeIdGenerator generator = new SnowflakeIdGenerator(8, WorkerIdLease.permanent(8), clock, 2L);

        generator.nextId();

        assertThatThrownBy(generator::nextId).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Clock moved backwards");
    }
}
