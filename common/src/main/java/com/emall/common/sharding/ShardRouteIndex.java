package com.emall.common.sharding;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongFunction;
import java.util.function.ToLongFunction;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class ShardRouteIndex {
    private static final String KEY_PREFIX = "emall:shard-route:";
    private static final Duration PENDING_ROUTE_TTL = Duration.ofMinutes(10);
    private static final int MAXIMUM_REBUILD_RECORDS = 100_000;
    private final StringRedisTemplate redisTemplate;
    private final boolean distributedRequired;
    private final ShardRouteDirectory directory;
    private final ShardRouteDirectoryProperties properties;
    private final Clock clock;
    private final BusinessMetrics metrics;

    ShardRouteIndex(StringRedisTemplate redisTemplate, boolean distributedRequired) {
        this(redisTemplate, distributedRequired, new InMemoryShardRouteDirectory(), new ShardRouteDirectoryProperties(),
                Clock.systemUTC(), BusinessMetrics.noop());
    }

    ShardRouteIndex(StringRedisTemplate redisTemplate, boolean distributedRequired, ShardRouteDirectory directory,
            ShardRouteDirectoryProperties properties, Clock clock) {
        this(redisTemplate, distributedRequired, directory, properties, clock, BusinessMetrics.noop());
    }

    ShardRouteIndex(StringRedisTemplate redisTemplate, boolean distributedRequired, ShardRouteDirectory directory,
            ShardRouteDirectoryProperties properties, Clock clock, BusinessMetrics metrics) {
        this.redisTemplate = redisTemplate;
        this.distributedRequired = distributedRequired;
        this.directory = directory;
        this.properties = properties;
        this.clock = clock;
        this.metrics = metrics;
    }

    public static ShardRouteIndex local() {
        return new ShardRouteIndex(null, false);
    }

    public void bind(String namespace, String lookupKey, long shardKey) {
        write(namespace, lookupKey, shardKey, null, false);
    }

    public void bind(String namespace, String lookupKey, long shardKey, Duration ttl) {
        write(namespace, lookupKey, shardKey, ttl, false);
    }

    public void bindUnique(String namespace, String lookupKey, long shardKey) {
        write(namespace, lookupKey, shardKey, null, true);
    }

    public void publishCommittedUnique(String namespace, String lookupKey, long shardKey, Instant createdAt) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("route publication must follow the business transaction");
        }
        Duration retention = properties.retentionFor(namespace);
        Instant expiry = retention == null ? null : createdAt.plus(retention);
        if (expiry == null || expiry.isAfter(clock.instant())) {
            RouteCoordinates coordinates = coordinates(namespace, lookupKey);
            cache(coordinates.cacheKey(), directory.publish(namespace, coordinates.lookupHash(), shardKey, expiry));
        }
    }

    public OptionalLong authoritativeOwner(String namespace, String lookupKey) {
        var coordinates = coordinates(namespace, lookupKey);
        return directory.resolve(namespace, coordinates.lookupHash()).filter(route -> !route.expired(clock.instant()))
                .map(route -> OptionalLong.of(route.shardKey())).orElseGet(OptionalLong::empty);
    }

    public void claimRetainedOwner(String namespace, String lookupKey, long shardKey) {
        Duration retention = properties.requiredWriteRetention(namespace);
        confirmWriteOwner(namespace, lookupKey, shardKey, clock.instant().plus(retention));
    }

    public long ownerBeforeMutation(String namespace, long entityId) {
        return ownerBeforeMutation(namespace, Long.toString(entityId), () -> entityId);
    }

    public long ownerBeforeMutation(String namespace, String lookupKey, java.util.function.LongSupplier localFallback) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("mutable route lookup must precede the business transaction");
        }
        var owner = authoritativeOwner(namespace, lookupKey);
        if (owner.isPresent()) {
            return owner.getAsLong();
        }
        if (distributedRequired) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "required global shard route does not exist");
        }
        return localFallback.getAsLong();
    }

    public void publishActiveCommittedUnique(String namespace, String lookupKey, long shardKey, Instant createdAt) {
        Duration retention = properties.retentionFor(namespace);
        confirmWriteOwner(namespace, lookupKey, shardKey, retention == null ? null : createdAt.plus(retention));
    }

    private void confirmWriteOwner(String namespace, String lookupKey, long shardKey, Instant expiry) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("request ownership must be claimed before the local transaction");
        }
        requireWriteWindow(expiry);
        var coordinates = coordinates(namespace, lookupKey);
        var record = directory.publish(namespace, coordinates.lookupHash(), shardKey, expiry);
        if (record == null || !namespace.equals(record.namespace())
                || !coordinates.lookupHash().equals(record.lookupHash()) || record.shardKey() != shardKey
                || (record.expiresAt() == null) != (expiry == null)) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "directory did not confirm the requested owner");
        }
        requireWriteWindow(record.expiresAt());
        cache(coordinates.cacheKey(), record);
    }

    private void requireWriteWindow(Instant expiry) {
        if (expiry != null
                && !expiry.isAfter(clock.instant().plus(ShardRouteDirectoryProperties.MINIMUM_WRITE_WINDOW))) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "insufficient request ownership window for a write");
        }
    }

    public void bindUniqueTransactional(String namespace, String lookupKey, long shardKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            bindUnique(namespace, lookupKey, shardKey);
            return;
        }
        RouteCoordinates coordinates = coordinates(namespace, lookupKey);
        for (var synchronization : TransactionSynchronizationManager.getSynchronizations()) {
            if (synchronization instanceof Binding binding && binding.belongsTo(this, coordinates)) {
                requireOwner(binding.initial, shardKey);
                return;
            }
        }
        Optional<ShardRouteRecord> previous = directory.resolve(namespace, coordinates.lookupHash());
        previous.ifPresent(route -> requireOwner(route, shardKey));
        ShardRouteRecord initial = previous.orElseGet(() -> directory.reserveIfAbsent(namespace,
                coordinates.lookupHash(), shardKey, clock.instant().plus(PENDING_ROUTE_TTL)));
        TransactionSynchronizationManager
                .registerSynchronization(new Binding(coordinates, initial, previous.isEmpty()));
    }

    private static void requireOwner(ShardRouteRecord route, long shardKey) {
        if (route.shardKey() != shardKey) {
            throw new BusinessException(ErrorCode.CONFLICT, "global route already has another owner");
        }
    }

    private final class Binding implements TransactionSynchronization {
        private final RouteCoordinates coordinates;
        private final ShardRouteRecord initial;
        private final boolean newlyReserved;
        private ShardRouteRecord confirmed;

        private Binding(RouteCoordinates coordinates, ShardRouteRecord initial, boolean newlyReserved) {
            this.coordinates = coordinates;
            this.initial = initial;
            this.newlyReserved = newlyReserved;
        }

        private boolean belongsTo(ShardRouteIndex index, RouteCoordinates key) {
            return ShardRouteIndex.this == index && coordinates.equals(key);
        }

        @Override
        public void beforeCommit(boolean readOnly) {
            Duration retention = properties.retentionFor(initial.namespace());
            Instant expiry = retention == null ? null : clock.instant().plus(retention);
            confirmed = directory.changeExpiryIfCurrent(initial, expiry).orElseThrow(
                    () -> new BusinessException(ErrorCode.CONFLICT, "route reservation changed or expired"));
        }

        @Override
        public void afterCompletion(int status) {
            if (status == STATUS_COMMITTED) {
                evict(coordinates.cacheKey());
            } else if (status == STATUS_ROLLED_BACK && (newlyReserved || confirmed != null)) {
                try {
                    // A new reservation expires in place; a preexisting owner regains its original
                    // retention.
                    directory.changeExpiryIfCurrent(confirmed == null ? initial : confirmed,
                            newlyReserved ? initial.updatedAt() : initial.expiresAt());
                } finally {
                    evict(coordinates.cacheKey());
                }
            }
        }
    }

    public OptionalLong resolve(String namespace, String lookupKey) {
        RouteCoordinates coordinates = coordinates(namespace, lookupKey);
        OptionalLong cached = cached(coordinates.cacheKey());
        if (cached.isPresent()) {
            return cached;
        }
        return resolveDirectory(namespace, coordinates);
    }

    public <T> Optional<T> readById(String namespace, long id, LongFunction<Optional<T>> load,
            ToLongFunction<T> owner) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("routed reads must start outside a business transaction");
        }
        var key = coordinates(namespace, Long.toString(id));
        var hint = cached(key.cacheKey());
        Optional<T> initial = Optional.empty();
        if (hint.isPresent()) {
            initial = load.apply(hint.getAsLong());
            if (initial.isPresent() && owner.applyAsLong(initial.get()) == hint.getAsLong()) {
                return initial;
            }
        }
        // Recheck a miss or a row found on a shared physical shard only once.
        var current = resolveDirectory(namespace, key);
        if (current.isEmpty() && distributedRequired) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "required global shard route does not exist");
        }
        long target = current.orElse(id);
        var found = hint.isPresent() && hint.getAsLong() == target ? initial : load.apply(target);
        if (current.isPresent() && found.isPresent() && owner.applyAsLong(found.get()) != target) {
            throw new BusinessException(ErrorCode.CONFLICT, "row owner does not match the global shard route");
        }
        return found;
    }

    private OptionalLong resolveDirectory(String namespace, RouteCoordinates coordinates) {
        Optional<ShardRouteRecord> route = directory.resolve(namespace, coordinates.lookupHash());
        metrics.increment(BusinessMetricNames.SHARD_ROUTE_DIRECTORY_LOOKUP, "result",
                route.isPresent() ? "found" : "missing");
        if (route.isEmpty() || route.get().expired(clock.instant())) {
            return OptionalLong.empty();
        }
        cache(coordinates.cacheKey(), route.get());
        return OptionalLong.of(route.get().shardKey());
    }

    public long resolveRequired(String namespace, String lookupKey, long localFallback) {
        OptionalLong route = resolve(namespace, lookupKey);
        if (route.isPresent()) {
            return route.getAsLong();
        }
        if (distributedRequired) {
            throw new BusinessException(ErrorCode.NOT_FOUND, "required global shard route does not exist");
        }
        return localFallback;
    }

    public void removeIfOwned(String namespace, String lookupKey, long shardKey) {
        RouteCoordinates coordinates = coordinates(namespace, lookupKey);
        if (directory.removeIfOwned(namespace, coordinates.lookupHash(), shardKey)) {
            evict(coordinates.cacheKey());
        }
    }

    public void removeIfOwnedTransactional(String namespace, String lookupKey, long shardKey) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            removeIfOwned(namespace, lookupKey, shardKey);
            return;
        }
        RouteCoordinates coordinates = coordinates(namespace, lookupKey);
        Optional<ShardRouteRecord> previous = directory.resolve(namespace, coordinates.lookupHash());
        if (previous.isEmpty() || previous.get().shardKey() != shardKey) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    ShardRouteRecord observed = previous.orElseThrow();
                    directory.changeExpiryIfCurrent(observed, observed.updatedAt());
                } finally {
                    evict(coordinates.cacheKey());
                }
            }
        });
    }

    public int rebuildCache() {
        return rebuildCache(null, MAXIMUM_REBUILD_RECORDS).rebuilt();
    }

    public ShardRouteCacheRebuildResult rebuildCache(String startCursor, int requestedLimit) {
        if (redisTemplate == null) {
            if (distributedRequired) {
                throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "no Redis cache available for rebuild");
            }
            return new ShardRouteCacheRebuildResult(0, startCursor, true);
        }
        int limit = Math.max(1, Math.min(requestedLimit, MAXIMUM_REBUILD_RECORDS));
        int rebuilt = 0;
        int scanned = 0;
        String cursor = startCursor;
        String nextCursor;
        var cursors = new java.util.HashSet<String>();
        cursors.add(startCursor);
        do {
            int pageLimit = Math.min(1000, limit - scanned);
            ShardRoutePage page = directory.scan(cursor, pageLimit);
            if (page == null || page.routes().size() > pageLimit) {
                throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "directory returned an invalid page");
            }
            nextCursor = page.nextCursor();
            if (nextCursor != null) {
                var last = page.routes().isEmpty() ? null : page.routes().get(page.routes().size() - 1);
                if (last == null || !nextCursor.equals(last.namespace() + ':' + last.lookupHash())
                        || !cursors.add(nextCursor)) {
                    throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "directory scan failed to advance");
                }
            }
            for (ShardRouteRecord route : page.routes()) {
                if (cache(cacheKey(route.namespace(), route.lookupHash()), route, true)) {
                    rebuilt++;
                }
            }
            scanned += page.routes().size();
            cursor = nextCursor;
        } while (nextCursor != null && scanned < limit);
        metrics.recordGauge(BusinessMetricNames.SHARD_ROUTE_CACHE_REBUILT, rebuilt);
        return new ShardRouteCacheRebuildResult(rebuilt, nextCursor, nextCursor == null);
    }

    private ShardRouteRecord write(String namespace, String lookupKey, long shardKey, Duration requestedTtl,
            boolean unique) {
        RouteCoordinates coordinates = coordinates(namespace, lookupKey);
        Duration retention = requestedTtl == null ? properties.retentionFor(namespace) : requestedTtl;
        Instant expiresAt = retention == null ? null : clock.instant().plus(retention);
        ShardRouteRecord route = directory.bind(namespace, coordinates.lookupHash(), shardKey, expiresAt, unique);
        cache(coordinates.cacheKey(), route);
        return route;
    }

    private OptionalLong cached(String key) {
        if (redisTemplate == null) {
            return OptionalLong.empty();
        }
        try {
            String value = redisTemplate.opsForValue().get(key);
            if (value == null) {
                metrics.increment(BusinessMetricNames.SHARD_ROUTE_CACHE_MISS, "reason", "absent");
                return OptionalLong.empty();
            }
            metrics.increment(BusinessMetricNames.SHARD_ROUTE_CACHE_HIT);
            return OptionalLong.of(Long.parseLong(value));
        } catch (NumberFormatException ex) {
            metrics.increment(BusinessMetricNames.SHARD_ROUTE_CACHE_MISS, "reason", "invalid");
            evict(key);
            return OptionalLong.empty();
        } catch (RuntimeException ex) {
            metrics.increment(BusinessMetricNames.SHARD_ROUTE_CACHE_MISS, "reason", "redis-error");
            return OptionalLong.empty();
        }
    }

    private void cache(String key, ShardRouteRecord route) {
        cache(key, route, false);
    }

    private boolean cache(String key, ShardRouteRecord route, boolean rebuilding) {
        if (redisTemplate == null) {
            return false;
        }
        Duration ttl = properties.getCacheTtl();
        if (route.expiresAt() != null) {
            Duration remaining = Duration.between(clock.instant(), route.expiresAt());
            if (remaining.isNegative() || remaining.isZero()) {
                return false;
            }
            if (ttl == null || remaining.compareTo(ttl) < 0) {
                ttl = remaining;
            }
        }
        if (ttl == null || ttl.isNegative() || ttl.isZero()) {
            throw new IllegalStateException("route cache TTL must be positive");
        }
        try {
            if (rebuilding) {
                // An older scan must not overwrite a concurrent live binding.
                Boolean inserted = redisTemplate.opsForValue().setIfAbsent(key, Long.toString(route.shardKey()), ttl);
                if (inserted == null) {
                    throw new IllegalStateException("cache did not acknowledge the rebuild");
                }
                return inserted;
            }
            redisTemplate.opsForValue().set(key, Long.toString(route.shardKey()), ttl);
            return true;
        } catch (RuntimeException ex) {
            if (rebuilding) {
                var unavailable =
                        new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "Redis cache rebuild write failed");
                unavailable.initCause(ex);
                throw unavailable;
            }
            return false;
        }
    }

    private void evict(String key) {
        if (redisTemplate != null) {
            try {
                redisTemplate.delete(key);
            } catch (RuntimeException ignored) {
                // A stale cache entry expires naturally and cannot delete authoritative data.
            }
        }
    }

    private RouteCoordinates coordinates(String namespace, String lookupKey) {
        if (namespace == null || namespace.isBlank() || lookupKey == null || lookupKey.isBlank()) {
            throw new IllegalArgumentException("route namespace and lookup key must not be blank");
        }
        String lookupHash = lookupHash(lookupKey);
        return new RouteCoordinates(namespace, lookupHash, cacheKey(namespace, lookupHash));
    }

    private String cacheKey(String namespace, String lookupHash) {
        return KEY_PREFIX + namespace + ':' + lookupHash;
    }

    public static String lookupHash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 digest is unavailable", ex);
        }
    }

    public void releaseErasedMobile(String lookupHash, long erasedUserId) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("mobile release must run outside the profile transaction");
        }
        directory.releaseErasedMobile(lookupHash, erasedUserId);
        evict(cacheKey("user-mobile", lookupHash));
    }

    private record RouteCoordinates(String namespace, String lookupHash, String cacheKey) {
    }
}
