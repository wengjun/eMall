package com.emall.common.sharding;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicReference;

public class InMemoryShardRouteDirectory implements ShardRouteDirectory {
    private final ConcurrentMap<RouteKey, ShardRouteRecord> routes = new ConcurrentHashMap<>();
    private final Set<Long> erasedMobileOwners = ConcurrentHashMap.newKeySet();
    private final Object[] mobileOwnerLocks = new Object[64];
    private final Clock clock;

    public InMemoryShardRouteDirectory() {
        this(Clock.systemUTC());
    }

    InMemoryShardRouteDirectory(Clock clock) {
        this.clock = clock;
        java.util.Arrays.setAll(mobileOwnerLocks, ignored -> new Object());
    }

    @Override
    public Optional<ShardRouteRecord> resolve(String namespace, String lookupHash) {
        RouteKey key = new RouteKey(namespace, lookupHash);
        ShardRouteRecord route = routes.get(key);
        if (route == null) {
            return Optional.empty();
        }
        if (route.expired(clock.instant())) {
            if (!"user-mobile".equals(namespace)) {
                routes.remove(key, route);
            }
            return Optional.empty();
        }
        return Optional.of(route);
    }

    @Override
    public ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            boolean unique) {
        return bind(namespace, lookupHash, shardKey, expiresAt, unique ? WriteMode.UNIQUE : WriteMode.REPLACE);
    }

    @Override
    public ShardRouteRecord publish(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        return bind(namespace, lookupHash, shardKey, expiresAt, WriteMode.PUBLISH);
    }

    @Override
    public ShardRouteRecord reserveIfAbsent(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        return bind(namespace, lookupHash, shardKey, expiresAt, WriteMode.RESERVE);
    }

    private ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            WriteMode mode) {
        if ("user-mobile".equals(namespace)) {
            synchronized (mobileOwnerLock(shardKey)) {
                if (erasedMobileOwners.contains(shardKey)) {
                    throw new BusinessException(ErrorCode.CONFLICT, "erased account cannot acquire a mobile route");
                }
                return updateRoute(namespace, lookupHash, shardKey, expiresAt,
                        mode == WriteMode.REPLACE ? WriteMode.UNIQUE : mode);
            }
        }
        return updateRoute(namespace, lookupHash, shardKey, expiresAt, mode);
    }

    private ShardRouteRecord updateRoute(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            WriteMode mode) {
        RouteKey key = new RouteKey(namespace, lookupHash);
        return routes.compute(key, (ignored, existing) -> {
            Instant now = clock.instant();
            if (mode == WriteMode.PUBLISH && expiresAt != null && !expiresAt.isAfter(now)) {
                throw new BusinessException(ErrorCode.CONFLICT, "committed route already expired");
            }
            if (existing != null && !existing.expired(now)) {
                if (mode == WriteMode.RESERVE || mode != WriteMode.REPLACE && existing.shardKey() != shardKey) {
                    throw new BusinessException(ErrorCode.CONFLICT,
                            "global route key already belongs to another entity");
                }
                if (mode == WriteMode.PUBLISH && existing.covers(expiresAt)) {
                    return existing;
                }
            }
            long nextVersion = existing == null ? 1L : existing.version() + 1;
            Instant createdAt = existing == null ? now : existing.createdAt();
            return new ShardRouteRecord(namespace, lookupHash, shardKey, nextVersion, expiresAt, createdAt, now);
        });
    }

    @Override
    public Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected, Instant expiresAt) {
        if ("user-mobile".equals(expected.namespace())) {
            synchronized (mobileOwnerLock(expected.shardKey())) {
                return erasedMobileOwners.contains(expected.shardKey())
                        ? Optional.empty()
                        : updateExpiry(expected, expiresAt);
            }
        }
        return updateExpiry(expected, expiresAt);
    }

    private Optional<ShardRouteRecord> updateExpiry(ShardRouteRecord expected, Instant expiresAt) {
        var result = new AtomicReference<ShardRouteRecord>();
        routes.computeIfPresent(new RouteKey(expected.namespace(), expected.lookupHash()), (key, current) -> {
            Instant now = clock.instant();
            if (!current.equals(expected) || current.expired(now)) {
                return current;
            }
            var next = new ShardRouteRecord(current.namespace(), current.lookupHash(), current.shardKey(),
                    current.version() + 1, expiresAt, current.createdAt(), now);
            result.set(next);
            return next;
        });
        return Optional.ofNullable(result.get());
    }

    @Override
    public boolean removeIfOwned(String namespace, String lookupHash, long shardKey, Long expectedVersion) {
        RouteKey key = new RouteKey(namespace, lookupHash);
        ShardRouteRecord current = routes.get(key);
        boolean versionMatches = expectedVersion == null || current != null && current.version() == expectedVersion;
        return current != null && versionMatches && current.shardKey() == shardKey && routes.remove(key, current);
    }

    @Override
    public boolean releaseErasedMobile(String lookupHash, long erasedUserId) {
        synchronized (mobileOwnerLock(erasedUserId)) {
            erasedMobileOwners.add(erasedUserId);
            return expireMobileRoute(lookupHash, erasedUserId);
        }
    }

    private Object mobileOwnerLock(long owner) {
        return mobileOwnerLocks[Math.floorMod(Long.hashCode(owner), mobileOwnerLocks.length)];
    }

    private boolean expireMobileRoute(String lookupHash, long erasedUserId) {
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        routes.computeIfPresent(new RouteKey("user-mobile", lookupHash), (key, current) -> {
            var now = clock.instant();
            if (current.shardKey() != erasedUserId || current.expired(now)) {
                return current;
            }
            released.set(true);
            return new ShardRouteRecord(current.namespace(), lookupHash, erasedUserId,
                    Math.incrementExact(current.version()), current.createdAt(), current.createdAt(), now);
        });
        return released.get();
    }

    @Override
    public ShardRoutePage scan(String cursor, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 1000));
        List<ShardRouteRecord> sorted = routes.values().stream().filter(route -> !route.expired(clock.instant()))
                .sorted(Comparator.comparing(this::cursor))
                .filter(route -> cursor == null || cursor(route).compareTo(cursor) > 0).limit(boundedLimit + 1L)
                .toList();
        boolean hasMore = sorted.size() > boundedLimit;
        List<ShardRouteRecord> page = hasMore ? sorted.subList(0, boundedLimit) : sorted;
        String nextCursor = hasMore ? cursor(page.get(page.size() - 1)) : null;
        return new ShardRoutePage(page, nextCursor);
    }

    private String cursor(ShardRouteRecord route) {
        return route.namespace() + ':' + route.lookupHash();
    }

    private record RouteKey(String namespace, String lookupHash) {
    }
}
