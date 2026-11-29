package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.ShardRoutingOperations;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class PartitionedShardWorkCoordinatorTest {
    @Test
    void overlappingInvocationsDoNotRepeatAPartitionWithinOnePage() throws Exception {
        var firstEntered = new java.util.concurrent.CountDownLatch(1);
        var finish = new java.util.concurrent.CountDownLatch(1);
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        var visited = new ArrayList<Integer>();
        try (var coordinator =
                new PartitionedShardWorkCoordinator(new RecordingShardRouting(2), new RecordingTaskLock(true))) {
            var first = executor.submit(
                    () -> coordinator.executeLogicalPartitions("shared", 2, 2, Duration.ofSeconds(10), lease -> {
                        visited.add(lease.shardIndex());
                        firstEntered.countDown();
                        try {
                            assertThat(finish.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        return 1;
                    }));
            assertThat(firstEntered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(coordinator.executeLogicalPartitions("shared", 2, 1, Duration.ofSeconds(10), lease -> {
                assertThat(lease.shardIndex()).isOne();
                return 1;
            })).isOne();
            finish.countDown();
            assertThat(first.get(5, java.util.concurrent.TimeUnit.SECONDS)).isOne();
            assertThat(visited).containsExactly(0);
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aPersistentlyUnavailableFirstPartitionCannotStarveTheRestOfItsPage() {
        var routing = new RecordingShardRouting(16);
        try (var coordinator = new PartitionedShardWorkCoordinator(routing, new RecordingTaskLock(true))) {
            var successes = new java.util.HashSet<Integer>();
            PartitionedShardWorkCoordinator.ShardPartitionTask action = lease -> {
                if (lease.shardIndex() == 0) {
                    throw new IllegalStateException("unavailable partition");
                }
                successes.add(lease.shardIndex());
                return 1;
            };
            for (int cycle = 0; cycle < 4; cycle++) {
                int previousVisits = routing.visitedShards.size();
                try {
                    coordinator.execute("drain", "pending", 8, Duration.ofSeconds(3), action);
                } catch (IllegalStateException failure) {
                    assertThat(failure).hasMessage("unavailable partition");
                }
                assertThat(routing.visitedShards.size() - previousVisits).isBetween(1, 8);
            }
            assertThat(successes)
                    .containsExactlyInAnyOrderElementsOf(java.util.stream.IntStream.range(1, 16).boxed().toList());
        }
    }

    @Test
    void shouldVisitOnlyTheBoundedRoundRobinPartitions() {
        RecordingShardRouting routing = new RecordingShardRouting(1_024);
        RecordingTaskLock lock = new RecordingTaskLock(true);
        try (PartitionedShardWorkCoordinator coordinator = new PartitionedShardWorkCoordinator(routing, lock)) {
            assertThat(coordinator.execute("order.saga.recover", "order_create_saga", 4, Duration.ofSeconds(30),
                    lease -> 1)).isEqualTo(4);
            assertThat(coordinator.execute("order.saga.recover", "order_create_saga", 4, Duration.ofSeconds(30),
                    lease -> 1)).isEqualTo(4);
        }

        assertThat(routing.visitedShards).containsExactly(0, 1, 2, 3, 4, 5, 6, 7);
        assertThat(lock.acquiredNames).containsExactly("order.saga.recover.partition-0",
                "order.saga.recover.partition-1", "order.saga.recover.partition-2", "order.saga.recover.partition-3",
                "order.saga.recover.partition-4", "order.saga.recover.partition-5", "order.saga.recover.partition-6",
                "order.saga.recover.partition-7");
    }

    @Test
    void shouldEventuallyVisitAllOneThousandTwentyFourPartitionsWithoutUnboundedFanOut() {
        RecordingShardRouting routing = new RecordingShardRouting(1_024);
        RecordingTaskLock lock = new RecordingTaskLock(true);
        try (PartitionedShardWorkCoordinator coordinator = new PartitionedShardWorkCoordinator(routing, lock)) {
            for (int round = 0; round < 128; round++) {
                assertThat(coordinator.execute("inventory.expire", "inventory_reservation", 8, Duration.ofSeconds(30),
                        lease -> 1)).isEqualTo(8);
            }
        }

        assertThat(routing.visitedShards).hasSize(1_024).doesNotHaveDuplicates().contains(0, 1_023);
    }

    @Test
    void shouldLeaseLogicalPartitionsWithoutRoutingToPhysicalDatabases() {
        RecordingShardRouting routing = new RecordingShardRouting(1);
        RecordingTaskLock lock = new RecordingTaskLock(true);
        List<Integer> visited = new ArrayList<>();
        try (PartitionedShardWorkCoordinator coordinator = new PartitionedShardWorkCoordinator(routing, lock)) {
            assertThat(coordinator.executeLogicalPartitions("identity.reconcile", 256, 4, Duration.ofSeconds(30),
                    lease -> {
                        visited.add(lease.shardIndex());
                        return 1;
                    })).isEqualTo(4);
        }

        assertThat(visited).containsExactly(0, 1, 2, 3);
        assertThat(routing.visitedShards).isEmpty();
    }

    @Test
    void expiresLocallyEvenWhenTheHeartbeatExecutorIsStalled() throws Exception {
        var scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        var unblock = new java.util.concurrent.CountDownLatch(1);
        scheduler.submit(() -> {
            unblock.await();
            return null;
        });
        var lock = new InMemoryDistributedTaskLock(java.time.Clock.systemUTC(), "worker");
        try (var coordinator = new PartitionedShardWorkCoordinator(new RecordingShardRouting(1), lock, scheduler)) {
            assertThatThrownBy(
                    () -> coordinator.executeLogicalPartitions("stalled", 1, 1, Duration.ofMillis(300), lease -> {
                        sleep(400);
                        lease.requireValid();
                        throw new AssertionError("expired worker continued without a renewal");
                    })).isInstanceOf(TaskLeaseLostException.class);
            assertThat(lock.tryLock("stalled.partition-0", Duration.ofSeconds(1))).isPresent();
        } finally {
            unblock.countDown();
            scheduler.shutdownNow();
        }
    }

    @Test
    void shouldRenewSlowPartitionAndAbortWhenRenewalIsLost() {
        RecordingShardRouting routing = new RecordingShardRouting(1);
        RecordingTaskLock healthyLock = new RecordingTaskLock(true);
        try (PartitionedShardWorkCoordinator coordinator = new PartitionedShardWorkCoordinator(routing, healthyLock)) {
            assertThat(coordinator.execute("slow", "orders", 1, Duration.ofMillis(300), lease -> {
                sleep(220);
                lease.requireValid();
                return 1;
            })).isEqualTo(1);
        }
        assertThat(healthyLock.renewals.get()).isGreaterThanOrEqualTo(1);

        RecordingTaskLock failedLock = new RecordingTaskLock(false);
        try (PartitionedShardWorkCoordinator coordinator = new PartitionedShardWorkCoordinator(routing, failedLock)) {
            assertThatThrownBy(() -> coordinator.execute("lost", "orders", 1, Duration.ofMillis(300), lease -> {
                sleep(220);
                lease.requireValid();
                return 1;
            })).isInstanceOf(TaskLeaseLostException.class);
        }
    }

    private void sleep(long milliseconds) {
        try {
            Thread.sleep(milliseconds);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(exception);
        }
    }

    private static final class RecordingTaskLock implements DistributedTaskLock {
        private final List<String> acquiredNames = new CopyOnWriteArrayList<>();
        private final AtomicInteger renewals = new AtomicInteger();
        private final boolean renewalResult;

        private RecordingTaskLock(boolean renewalResult) {
            this.renewalResult = renewalResult;
        }

        @Override
        public java.util.Optional<Lease> tryLock(String lockName, Duration ttl) {
            acquiredNames.add(lockName);
            return java.util.Optional.of(Lease.create(lockName, "worker"));
        }

        @Override
        public boolean renew(Lease lease, Duration ttl) {
            renewals.incrementAndGet();
            return renewalResult;
        }

        @Override
        public void unlock(Lease lease) {
        }
    }

    private static final class RecordingShardRouting implements ShardRoutingOperations {
        private final int shardCount;
        private final List<Integer> visitedShards = new ArrayList<>();

        private RecordingShardRouting(int shardCount) {
            this.shardCount = shardCount;
        }

        @Override
        public <T> T execute(String logicalTable, long shardKey, Supplier<T> action) {
            return action.get();
        }

        @Override
        public <T> T execute(String logicalTable, String shardKey, Supplier<T> action) {
            return action.get();
        }

        @Override
        public <T> T executePhysicalShard(String logicalTable, int shardIndex, Supplier<T> action) {
            visitedShards.add(shardIndex);
            return action.get();
        }

        @Override
        public int physicalShardCount(String logicalTable) {
            return shardCount;
        }
    }
}
