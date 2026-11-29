package com.emall.common.task;

import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

public class PartitionedShardWorkCoordinator implements AutoCloseable {
    private final ShardRoutingOperations shardRoutingOperations;
    private final DistributedTaskLock taskLock;
    private final BusinessMetrics businessMetrics;
    private final ScheduledExecutorService heartbeatExecutor;
    private final ConcurrentMap<String, AtomicInteger> taskCursors = new ConcurrentHashMap<>();

    public PartitionedShardWorkCoordinator(ShardRoutingOperations shardRoutingOperations,
            DistributedTaskLock taskLock) {
        this(shardRoutingOperations, taskLock, BusinessMetrics.noop(),
                Executors.newSingleThreadScheduledExecutor(new HeartbeatThreadFactory()));
    }

    public PartitionedShardWorkCoordinator(ShardRoutingOperations shardRoutingOperations, DistributedTaskLock taskLock,
            BusinessMetrics businessMetrics) {
        this(shardRoutingOperations, taskLock, businessMetrics,
                Executors.newSingleThreadScheduledExecutor(new HeartbeatThreadFactory()));
    }

    PartitionedShardWorkCoordinator(ShardRoutingOperations shardRoutingOperations, DistributedTaskLock taskLock,
            ScheduledExecutorService heartbeatExecutor) {
        this(shardRoutingOperations, taskLock, BusinessMetrics.noop(), heartbeatExecutor);
    }

    private PartitionedShardWorkCoordinator(ShardRoutingOperations shardRoutingOperations, DistributedTaskLock taskLock,
            BusinessMetrics businessMetrics, ScheduledExecutorService heartbeatExecutor) {
        this.shardRoutingOperations = Objects.requireNonNull(shardRoutingOperations);
        this.taskLock = Objects.requireNonNull(taskLock);
        this.businessMetrics = Objects.requireNonNull(businessMetrics);
        this.heartbeatExecutor = Objects.requireNonNull(heartbeatExecutor);
    }

    public int execute(String taskName, String logicalTable, int maxPartitions, Duration leaseTtl,
            ShardPartitionTask task) {
        validate(taskName, logicalTable, maxPartitions, leaseTtl, task);
        var keys = shardRoutingOperations.writablePhysicalKeys(logicalTable);
        return executePartitions(taskName, logicalTable, keys, keys.size(), maxPartitions, leaseTtl, task);
    }

    public int executeLogicalPartitions(String taskName, int partitionCount, int maxPartitions, Duration leaseTtl,
            ShardPartitionTask task) {
        validateLogical(taskName, partitionCount, maxPartitions, leaseTtl, task);
        return executePartitions(taskName, null, null, partitionCount, maxPartitions, leaseTtl, task);
    }

    private int executePartitions(String taskName, String logicalTable, java.util.List<String> keys, int partitionCount,
            int maxPartitions, Duration leaseTtl, ShardPartitionTask task) {
        if (partitionCount == 0) {
            return 0;
        }
        int partitionsToVisit = Math.min(partitionCount, maxPartitions);
        AtomicInteger cursor = taskCursors.computeIfAbsent(taskName, ignored -> new AtomicInteger());
        var visited = new java.util.HashSet<Integer>();
        int processed = 0;
        for (int offset = 0; offset < partitionsToVisit; offset++) {
            // Advance only for a slot we attempt. A failed shard must not skip the rest of
            // its page.
            int previous =
                    cursor.getAndUpdate(current -> (Math.floorMod(current, partitionCount) + 1) % partitionCount);
            int partition = Math.floorMod(previous, partitionCount);
            if (!visited.add(partition)) {
                break;
            }
            processed += executePartition(taskName, logicalTable,
                    keys == null ? Integer.toString(partition) : keys.get(partition), partition, leaseTtl, task);
        }
        return processed;
    }

    private int executePartition(String taskName, String logicalTable, String key, int shardIndex, Duration leaseTtl,
            ShardPartitionTask task) {
        String lockName = taskName + ".partition-" + key;
        long budget = leaseTtl.toNanos();
        long started = System.nanoTime();
        var acquisition = taskLock.tryLock(lockName, leaseTtl);
        if (acquisition.isEmpty()) {
            businessMetrics.increment(BusinessMetricNames.TASK_PARTITION_BUSY, "task", taskName);
            return 0;
        }
        businessMetrics.increment(BusinessMetricNames.TASK_PARTITION_ACQUIRED, "task", taskName);
        DistributedTaskLock.Lease token = acquisition.orElseThrow();
        PartitionLease lease = new PartitionLease(lockName, shardIndex, started + budget);
        long heartbeatMillis = Math.max(100L, leaseTtl.toMillis() / 3L);
        ScheduledFuture<?> heartbeat = null;
        try {
            lease.requireValid();
            heartbeat = heartbeatExecutor.scheduleWithFixedDelay(() -> {
                long renewalStart = System.nanoTime();
                try {
                    if (lease.isValid() && taskLock.renew(token, leaseTtl) && lease.isValid()) {
                        lease.validUntil.set(renewalStart + budget);
                        return;
                    }
                } catch (RuntimeException ignored) {
                    // An unacknowledged renewal cannot extend local authority.
                }
                if (lease.valid.getAndSet(false)) {
                    businessMetrics.increment(BusinessMetricNames.TASK_PARTITION_LEASE_LOST, "task", taskName);
                }
            }, heartbeatMillis, heartbeatMillis, TimeUnit.MILLISECONDS);
            int result = logicalTable == null
                    ? task.run(lease)
                    : shardRoutingOperations.withWritablePhysicalKey(logicalTable, key, () -> {
                        lease.requireValid();
                        return task.run(lease);
                    }, 0);
            lease.requireValid();
            businessMetrics.recordGauge("emall_task_partition_batch_size", result, "task", taskName, "partition",
                    Integer.toString(shardIndex));
            return result;
        } finally {
            lease.valid.set(false);
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            taskLock.unlock(token);
        }
    }

    private void validate(String taskName, String logicalTable, int maxPartitions, Duration leaseTtl,
            ShardPartitionTask task) {
        if (taskName == null || taskName.isBlank() || logicalTable == null || logicalTable.isBlank()) {
            throw new IllegalArgumentException("task name and logical table are required");
        }
        if (maxPartitions <= 0 || maxPartitions > 128) {
            throw new IllegalArgumentException("max partitions must be between 1 and 128");
        }
        if (leaseTtl == null || leaseTtl.toMillis() < 300) {
            throw new IllegalArgumentException("lease TTL must be at least 300 ms");
        }
        Objects.requireNonNull(task, "task must not be null");
    }

    private void validateLogical(String taskName, int partitionCount, int maxPartitions, Duration leaseTtl,
            ShardPartitionTask task) {
        if (taskName == null || taskName.isBlank()) {
            throw new IllegalArgumentException("task name is required");
        }
        if (partitionCount <= 0 || partitionCount > 4_096) {
            throw new IllegalArgumentException("partition count must be between 1 and 4096");
        }
        if (maxPartitions <= 0 || maxPartitions > 128) {
            throw new IllegalArgumentException("max partitions must be between 1 and 128");
        }
        if (leaseTtl == null || leaseTtl.toMillis() < 300) {
            throw new IllegalArgumentException("lease TTL must be at least 300 ms");
        }
        Objects.requireNonNull(task, "task must not be null");
    }

    @Override
    public void close() {
        heartbeatExecutor.shutdownNow();
    }

    @FunctionalInterface
    public interface ShardPartitionTask {
        int run(PartitionLease lease);
    }

    public static final class PartitionLease {
        private final String lockName;
        private final int shardIndex;
        private final AtomicBoolean valid = new AtomicBoolean(true);
        private final AtomicLong validUntil;

        private PartitionLease(String lockName, int shardIndex, long validUntil) {
            this.lockName = lockName;
            this.shardIndex = shardIndex;
            this.validUntil = new AtomicLong(validUntil);
        }

        public int shardIndex() {
            return shardIndex;
        }

        public boolean isValid() {
            return valid.get() && validUntil.get() - System.nanoTime() > 0;
        }

        public void requireValid() {
            if (!isValid()) {
                throw new TaskLeaseLostException(lockName);
            }
        }
    }

    private static final class HeartbeatThreadFactory implements ThreadFactory {
        @Override
        public Thread newThread(Runnable task) {
            Thread thread = new Thread(task, "emall-task-lease-heartbeat");
            thread.setDaemon(true);
            return thread;
        }
    }
}
