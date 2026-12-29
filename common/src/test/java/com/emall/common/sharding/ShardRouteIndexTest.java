package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class ShardRouteIndexTest {
    private final ShardRouteIndex routeIndex = ShardRouteIndex.local();

    @Test
    void delayedCommittedPublicationNeverShortensOrReassignsAnExistingBinding() {
        var now = java.time.Instant.parse("2026-07-01T00:00:00Z");
        var clock = Clock.fixed(now, java.time.ZoneOffset.UTC);
        var directory = new InMemoryShardRouteDirectory(clock);
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(), clock);
        String ns = "order-request";
        String hash = ShardRouteIndex.lookupHash("request");
        index.publishCommittedUnique(ns, "request", 11, now.minus(Duration.ofDays(31)));
        assertThat(directory.resolve(ns, hash)).isEmpty();
        index.publishCommittedUnique(ns, "request", 11, now.minus(Duration.ofDays(10)));
        var bound = directory.resolve(ns, hash).orElseThrow();
        assertThat(bound.expiresAt()).isEqualTo(now.plus(Duration.ofDays(20)));
        index.publishCommittedUnique(ns, "request", 11, now.minus(Duration.ofDays(20)));
        assertThat(directory.resolve(ns, hash)).contains(bound);
        assertThatThrownBy(() -> index.publishCommittedUnique(ns, "request", 12, now))
                .hasMessageContaining("another entity");
        index.publishCommittedUnique(ns, "request", 11, now);
        assertThat(directory.resolve(ns, hash).orElseThrow().expiresAt()).isEqualTo(now.plus(Duration.ofDays(30)));
        var permanent = directory.bind(ns, hash, 11, null, true);
        index.publishCommittedUnique(ns, "request", 11, now);
        assertThat(directory.resolve(ns, hash)).contains(permanent);
    }

    @Test
    void liveWritesNeverShortenAnExistingRouteOrMigrateAPermanentOwner() {
        var clock = Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
        var directory = new InMemoryShardRouteDirectory(clock);
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(), clock);
        String namespace = "payment-request";
        String hash = ShardRouteIndex.lookupHash("request");
        var original = directory.bind(namespace, hash, 7, clock.instant().plus(Duration.ofDays(60)), true);
        index.claimRetainedOwner(namespace, "request", 7);
        index.publishActiveCommittedUnique(namespace, "request", 7, clock.instant().minus(Duration.ofDays(1)));
        assertThat(directory.resolve(namespace, hash)).contains(original);
        var legacy = directory.bind(namespace, hash, 7, null, true);
        assertThatThrownBy(() -> index.claimRetainedOwner(namespace, "request", 7))
                .hasMessageContaining("did not confirm");
        assertThat(directory.resolve(namespace, hash)).contains(legacy);
    }

    @Test
    void overduePaymentWorkCannotSilentlySkipPublicationOrRenewFromRetryTime() {
        var clock = java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
        var directory = new InMemoryShardRouteDirectory(clock);
        var properties = new ShardRouteDirectoryProperties();
        properties.getRetention().put("payment-id", Duration.ofHours(1));
        var index = new ShardRouteIndex(null, true, directory, properties, clock);
        for (int age : new int[]{3601, 3540}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> index.publishActiveCommittedUnique("payment-id",
                    "stale", 9, clock.instant().minusSeconds(age))).hasMessageContaining("ownership window");
            assertThat(index.authoritativeOwner("payment-id", "stale")).isEmpty();
        }
        index.publishActiveCommittedUnique("payment-id", "live", 9, clock.instant().minusSeconds(1800));
        assertThat(directory.scan(null, 10).routes()).singleElement()
                .satisfies(route -> assertThat(route.expiresAt()).isEqualTo(clock.instant().plusSeconds(1800)));
    }

    @Test
    void requestOwnerReceivesBusinessRetentionInsteadOfARecoveryLease() {
        var now = java.time.Instant.parse("2026-01-01T00:00:00Z");
        var clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);
        var directory = new InMemoryShardRouteDirectory(clock);
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(), clock);
        index.claimRetainedOwner("order-request", "client-key", 7);
        assertThat(directory.scan(null, 10).routes()).singleElement()
                .satisfies(route -> assertThat(route.expiresAt()).isEqualTo(now.plus(Duration.ofDays(30))));
        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> index.claimRetainedOwner("order-request", "client-key", 8))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
    }

    @Test
    void refusesUnboundedRetentionAndAnInsufficientAcknowledgedWriteWindow() {
        var directory = mock(ShardRouteDirectory.class);
        var properties = new ShardRouteDirectoryProperties();
        var clock = java.time.Clock.fixed(java.time.Instant.EPOCH, java.time.ZoneOffset.UTC);
        var index = new ShardRouteIndex(null, true, directory, properties, clock);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> index.claimRetainedOwner("unknown", "key", 8))
                .isInstanceOf(IllegalStateException.class);
        when(directory.publish(any(), any(), org.mockito.ArgumentMatchers.eq(8L), any()))
                .thenAnswer(call -> new ShardRouteRecord(call.getArgument(0), call.getArgument(1), 8L, 1,
                        clock.instant().plusSeconds(30), clock.instant(), clock.instant()));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> index.claimRetainedOwner("payment-request", "key", 8))
                .hasMessageContaining("ownership window");
    }

    @AfterEach
    void clearSynchronization() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void repeatedBindingsInOneTransactionShareOneRevision() {
        TransactionSynchronizationManager.initSynchronization();
        routeIndex.bindUniqueTransactional("order-id", "1001", 2001);
        routeIndex.bindUniqueTransactional("order-id", "1001", 2001);
        org.assertj.core.api.Assertions
                .assertThatThrownBy(() -> routeIndex.bindUniqueTransactional("order-id", "1001", 3001))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
        var hooks = TransactionSynchronizationManager.getSynchronizations();
        assertThat(hooks).hasSize(1);
        hooks.get(0).beforeCommit(false);
        hooks.get(0).afterCompletion(TransactionSynchronization.STATUS_COMMITTED);
        assertThat(routeIndex.resolve("order-id", "1001")).hasValue(2001);
    }

    @Test
    void removesPendingUniqueRouteWhenTransactionRollsBack() {
        TransactionSynchronizationManager.initSynchronization();
        routeIndex.bindUniqueTransactional("order-id", "1001", 2001L);
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();

        synchronizations.forEach(
                synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        assertThat(routeIndex.resolve("order-id", "1001")).isEmpty();
    }

    @Test
    void failedRenewalDoesNotShortenAnExistingBindingOrUndoAConcurrentRebind() {
        var directory = new InMemoryShardRouteDirectory();
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(),
                java.time.Clock.systemUTC());
        index.bindUnique("order-id", "1001", 2001);
        TransactionSynchronizationManager.initSynchronization();
        index.bindUniqueTransactional("order-id", "1001", 2001);
        assertThat(directory.scan(null, 1).routes().get(0).expiresAt()).isNull();
        var sync = TransactionSynchronizationManager.getSynchronizations().get(0);
        sync.beforeCommit(false);
        index.bind("order-id", "1001", 3001);
        sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        assertThat(index.resolve("order-id", "1001")).hasValue(3001);
    }

    @Test
    void rollbackRestoresAnExistingExpiryWithoutRecreatingTheRecord() {
        var directory = new InMemoryShardRouteDirectory();
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(),
                java.time.Clock.systemUTC());
        index.bind("order-id", "1001", 2001, Duration.ofDays(2));
        var original = directory.scan(null, 1).routes().get(0);
        TransactionSynchronizationManager.initSynchronization();
        index.bindUniqueTransactional("order-id", "1001", 2001);
        var sync = TransactionSynchronizationManager.getSynchronizations().get(0);
        sync.beforeCommit(false);
        sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
        var restored = directory.scan(null, 1).routes().get(0);
        assertThat(restored.expiresAt()).isEqualTo(original.expiresAt());
        assertThat(restored.createdAt()).isEqualTo(original.createdAt());
        assertThat(restored.version()).isEqualTo(original.version() + 2);
    }

    @Test
    void releaseNeverExposesAnUncommittedDeletion() {
        routeIndex.bindUnique("coupon", "coupon-1", 3001L);
        TransactionSynchronizationManager.initSynchronization();
        routeIndex.removeIfOwnedTransactional("coupon", "coupon-1", 3001L);
        List<TransactionSynchronization> synchronizations = TransactionSynchronizationManager.getSynchronizations();

        assertThat(routeIndex.resolve("coupon", "coupon-1")).hasValue(3001L);
        synchronizations.forEach(synchronization -> synchronization.beforeCommit(false));
        assertThat(routeIndex.resolve("coupon", "coupon-1")).hasValue(3001L);
        synchronizations.forEach(
                synchronization -> synchronization.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));

        assertThat(routeIndex.resolve("coupon", "coupon-1")).hasValue(3001L);
    }

    @Test
    void committedReleaseOnlyRemovesTheVersionOriginallyObserved() {
        routeIndex.bindUnique("coupon", "coupon-1", 3001L);
        routeIndex.bindUnique("coupon", "coupon-2", 3001L);
        TransactionSynchronizationManager.initSynchronization();
        routeIndex.removeIfOwnedTransactional("coupon", "coupon-1", 3001L);
        routeIndex.removeIfOwnedTransactional("coupon", "coupon-2", 3001L);
        routeIndex.bindUnique("coupon", "coupon-2", 3001L);
        TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
        assertThat(routeIndex.resolve("coupon", "coupon-1")).isEmpty();
        assertThat(routeIndex.resolve("coupon", "coupon-2")).hasValue(3001L);
    }

    @Test
    void resolvesFromPersistentDirectoryWhenRedisIsUnavailable() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(any())).thenThrow(new IllegalStateException("redis unavailable"));
        InMemoryShardRouteDirectory directory = new InMemoryShardRouteDirectory();
        SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
        ShardRouteIndex index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(),
                java.time.Clock.systemUTC(), new BusinessMetrics(meterRegistry));

        index.bindUnique("order-id", "1001", 2001L);

        assertThat(index.resolve("order-id", "1001")).hasValue(2001L);
        assertThat(meterRegistry.counter(BusinessMetricNames.SHARD_ROUTE_CACHE_MISS, "reason", "redis-error").count())
                .isEqualTo(1.0);
        assertThat(meterRegistry.counter(BusinessMetricNames.SHARD_ROUTE_DIRECTORY_LOOKUP, "result", "found").count())
                .isEqualTo(1.0);
    }

    @Test
    void appliesFiniteRetentionToHighCardinalityRequestRoutes() {
        java.time.Clock clock =
                java.time.Clock.fixed(java.time.Instant.parse("2026-07-15T00:00:00Z"), java.time.ZoneOffset.UTC);
        InMemoryShardRouteDirectory directory = new InMemoryShardRouteDirectory(clock);
        ShardRouteIndex index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(), clock);

        index.bindUnique("order-request", "request-1", 2001L);

        ShardRouteRecord route = directory.scan(null, 10).routes().get(0);
        assertThat(Duration.between(route.createdAt(), route.expiresAt())).isEqualTo(Duration.ofDays(30));
    }

    @Test
    void rebuildsRedisCacheFromTheAuthoritativeDirectory() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        InMemoryShardRouteDirectory directory = new InMemoryShardRouteDirectory();
        ShardRouteIndex index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(),
                java.time.Clock.systemUTC());
        index.bindUnique("order-id", "1001", 2001L);
        index.bindUnique("order-id", "1002", 2002L);

        when(values.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        assertThat(index.rebuildCache()).isEqualTo(2);
    }

    @Test
    void unsuccessfulRedisWriteCannotCertifyRebuildButNormalReadsStillUseTheDirectory() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var directory = new InMemoryShardRouteDirectory();
        var index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(), Clock.systemUTC());
        index.bindUnique("order-id", "123", 12);
        org.mockito.Mockito.doThrow(new IllegalStateException("cache offline")).when(values).set(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any(Duration.class));
        assertThat(index.resolveRequired("order-id", "123", -1)).isEqualTo(12);
        when(values.setIfAbsent(any(), any(), any(Duration.class)))
                .thenThrow(new IllegalStateException("cache offline"));
        assertThatThrownBy(index::rebuildCache).hasRootCauseMessage("cache offline");
    }

    @Test
    void rechecksOnlyInvalidHintsAndNeverScansForAnOwner() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(any())).thenReturn("71", "72", "73", "71", "71");
        var directory = org.mockito.Mockito.spy(new InMemoryShardRouteDirectory());
        var index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(), Clock.systemUTC());
        index.bindUnique("order-id", "5", 71);
        var reads = new java.util.ArrayList<Long>();
        java.util.function.LongFunction<java.util.Optional<Long>> query = key -> {
            reads.add(key);
            return key == 72 ? java.util.Optional.empty() : java.util.Optional.of(71L);
        };
        assertThat(index.readById("order-id", 5, query, Long::longValue)).contains(71L);
        org.mockito.Mockito.verify(directory, org.mockito.Mockito.never()).resolve(any(), any());
        assertThat(index.readById("order-id", 5, query, Long::longValue)).contains(71L);
        assertThat(index.readById("order-id", 5, query, Long::longValue)).contains(71L);
        assertThatThrownBy(() -> index.readById("order-id", 5, key -> {
            throw new IllegalStateException("storage offline");
        }, Long::longValue)).hasMessage("storage offline");
        assertThatThrownBy(() -> index.readById("order-id", 5, key -> java.util.Optional.of(81L), Long::longValue))
                .hasMessageContaining("row owner");
        assertThat(reads).containsExactly(71L, 72L, 71L, 73L, 71L);
        org.mockito.Mockito.verify(directory, org.mockito.Mockito.times(3)).resolve("order-id",
                ShardRouteIndex.lookupHash("5"));
        org.mockito.Mockito.verify(directory, org.mockito.Mockito.never()).scan(any(),
                org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void anOlderRebuildCannotOverwriteALiveRouteOrClaimAnUnacknowledgedWrite() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var directory = new InMemoryShardRouteDirectory();
        var index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(), Clock.systemUTC());
        directory.bind("order-id", ShardRouteIndex.lookupHash("1"), 71, null, true);
        when(values.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(false).thenReturn(null);
        var result = index.rebuildCache(null, 1);
        assertThat(result.rebuilt()).isZero();
        assertThat(result.complete()).isTrue();
        org.mockito.Mockito.verify(values, org.mockito.Mockito.never()).set(any(), any(), any(Duration.class));
        assertThatThrownBy(index::rebuildCache).hasRootCauseMessage("cache did not acknowledge the rebuild");
    }

    @Test
    void mutationCannotTrustAStaleRedisHintOrGuessAnOwnerAfterAuthoritativeAbsence() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(org.mockito.ArgumentMatchers.anyString())).thenReturn("999");
        var directory = new InMemoryShardRouteDirectory();
        var index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(), Clock.systemUTC());
        var fallback = (java.util.function.LongSupplier) () -> {
            throw new AssertionError("unscoped read");
        };
        var request = "inventory-reservation";
        assertThat(index.resolve(request, "r")).hasValue(999);
        assertThatThrownBy(() -> index.ownerBeforeMutation(request, "r", fallback)).isInstanceOfSatisfying(
                com.emall.common.exception.BusinessException.class,
                ex -> assertThat(ex.errorCode()).isEqualTo(com.emall.common.api.ErrorCode.NOT_FOUND));
        index.claimRetainedOwner(request, "r", 71);
        assertThat(index.ownerBeforeMutation(request, "r", fallback)).isEqualTo(71);
    }

    @Test
    void rejectsAnEmptyPageClaimingMoreResults() {
        var directory = mock(ShardRouteDirectory.class);
        when(directory.scan(null, 10)).thenReturn(new ShardRoutePage(java.util.List.of(), "again"));
        var index = new ShardRouteIndex(mock(StringRedisTemplate.class), true, directory,
                new ShardRouteDirectoryProperties(), Clock.systemUTC());
        assertThatThrownBy(() -> index.rebuildCache(null, 10)).hasMessage("directory scan failed to advance");
    }

    @Test
    void rebuildsLargeRouteDirectoriesInBoundedCursorPages() {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        InMemoryShardRouteDirectory directory = new InMemoryShardRouteDirectory();
        ShardRouteIndex index = new ShardRouteIndex(redis, true, directory, new ShardRouteDirectoryProperties(),
                java.time.Clock.systemUTC());
        index.bindUnique("order-id", "1001", 2001L);
        index.bindUnique("order-id", "1002", 2002L);
        index.bindUnique("order-id", "1003", 2003L);

        when(values.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        ShardRouteCacheRebuildResult first = index.rebuildCache(null, 2);
        ShardRouteCacheRebuildResult second = index.rebuildCache(first.nextCursor(), 2);

        assertThat(first.rebuilt()).isEqualTo(2);
        assertThat(first.complete()).isFalse();
        assertThat(second.rebuilt()).isEqualTo(1);
        assertThat(second.complete()).isTrue();
    }
}
