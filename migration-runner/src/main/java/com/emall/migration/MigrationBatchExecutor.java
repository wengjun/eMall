package com.emall.migration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
public class MigrationBatchExecutor {
    private final MigrationTargetExecutor targetExecutor;

    public MigrationBatchExecutor(MigrationTargetExecutor targetExecutor) {
        this.targetExecutor = targetExecutor;
    }

    public void execute(List<MigrationTarget> targets, int maxParallelism, Duration timeout) {
        int threadCount = Math.min(maxParallelism, targets.size());
        var deadline = new MigrationDeadline(timeout);
        ExecutorService workers = Executors.newFixedThreadPool(threadCount);
        try {
            // Never queue more shards behind an in-flight wave. A failed wave must stop the
            // rollout.
            for (int start = 0; start < targets.size(); start += threadCount) {
                var wave = targets.subList(start, Math.min(start + threadCount, targets.size()));
                executeWave(workers, wave, deadline);
            }
        } catch (InterruptedException exception) {
            deadline.cancel();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("migration batch was interrupted", exception);
        } finally {
            workers.shutdownNow();
        }
    }

    private void executeWave(ExecutorService workers, List<MigrationTarget> wave, MigrationDeadline deadline)
            throws InterruptedException {
        List<Callable<Void>> tasks = wave.stream().<Callable<Void>>map(target -> () -> {
            deadline.run(() -> targetExecutor.execute(target));
            return null;
        }).toList();
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        long remaining = deadline.remainingNanos();
        if (remaining <= 0) {
            throw new IllegalStateException("migration batch failed: deadline exceeded before the next wave");
        }
        List<Future<Void>> results = workers.invokeAll(tasks, remaining, TimeUnit.NANOSECONDS);
        List<Throwable> failures = new ArrayList<>();
        for (int i = 0; i < results.size(); i++) {
            Future<Void> result = results.get(i);
            if (result.isCancelled()) {
                failures.add(new IllegalStateException("migration timeout on shard " + wave.get(i).shard()));
                continue;
            }
            try {
                result.get();
            } catch (ExecutionException exception) {
                failures.add(exception.getCause());
            }
        }
        if (!failures.isEmpty()) {
            var failure = new IllegalStateException("migration batch failed for service %s in wave %s"
                    .formatted(wave.get(0).service(), wave.stream().map(MigrationTarget::shard).toList()));
            failures.forEach(failure::addSuppressed);
            throw failure;
        }
    }
}
