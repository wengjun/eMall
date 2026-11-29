package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.jdbc.BadSqlGrammarException;

final class ConcurrentShardDrain {
    private ConcurrentShardDrain() {
    }

    static void measure(ShardBacklogWorker first, ShardBacklogWorker second, Set<Integer> completed, int total,
            int unavailable) throws Exception {
        var executor = Executors.newFixedThreadPool(3);
        var stop = new AtomicBoolean();
        var bothProgressing = new CountDownLatch(2);
        var failures = new AtomicInteger();
        var baseline = new ArrayList<Long>();
        for (int i = 0; i < 50; i++) {
            measurePointRead(first, i % total, unavailable, baseline);
        }
        try {
            var reads = executor.submit(() -> {
                var samples = new ArrayList<Long>();
                do {
                    measurePointRead(first, samples.size() % total, unavailable, samples);
                    Thread.sleep(10);
                } while (!stop.get());
                return samples;
            });
            var a = executor.submit(() -> runPages(first, completed, total, bothProgressing, failures));
            var b = executor.submit(() -> runPages(second, completed, total, bothProgressing, failures));
            int effectsA = a.get(4, TimeUnit.MINUTES);
            int effectsB = b.get(4, TimeUnit.MINUTES);
            stop.set(true);
            assertThat(effectsA).isPositive();
            assertThat(effectsB).isPositive();
            assertThat(failures.get()).as("Unavailable table encountered").isPositive();
            var concurrent = reads.get(10, TimeUnit.SECONDS);
            org.slf4j.LoggerFactory.getLogger(ConcurrentShardDrain.class)
                    .info("Backlog drill: {} targets, worker effects {}/{}, idle point read p99 {} us, "
                            + "concurrent p99 {} us for {} reads", total, effectsA, effectsB, p99(baseline),
                            p99(concurrent), concurrent.size());
        } finally {
            stop.set(true);
            executor.shutdownNow();
            assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static int runPages(ShardBacklogWorker worker, Set<Integer> completed, int total,
            CountDownLatch bothProgressing, AtomicInteger failures) {
        var effects = new AtomicInteger();
        for (int round = 0; round < 4 * total / ShardBacklogWorker.PAGE && completed.size() < total - 1; round++) {
            var visits = new AtomicInteger();
            try {
                worker.page(lease -> {
                    visits.incrementAndGet();
                    int result = ShardBacklogMySqlIT.drain(worker, completed, lease);
                    if (result != 0 && effects.incrementAndGet() == 1) {
                        bothProgressing.countDown();
                        try {
                            assertThat(bothProgressing.await(12, TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    }
                    return result;
                });
            } catch (BadSqlGrammarException ex) {
                assertThat(ex.getSQLException().getErrorCode()).as("MySQL table does not exist").isEqualTo(1146);
                failures.incrementAndGet();
            }
            assertThat(visits.get()).isLessThanOrEqualTo(ShardBacklogWorker.PAGE);
        }
        return effects.get();
    }

    private static void measurePointRead(ShardBacklogWorker worker, int key, int unavailable, List<Long> times) {
        long start = System.nanoTime();
        assertThat(worker.read(key == unavailable ? 0 : key)).isBetween(0, 1);
        times.add(TimeUnit.NANOSECONDS.toMicros(System.nanoTime() - start));
    }

    private static long p99(List<Long> samples) {
        return samples.stream().sorted().toList().get((int) Math.ceil(samples.size() * 0.99) - 1);
    }
}
