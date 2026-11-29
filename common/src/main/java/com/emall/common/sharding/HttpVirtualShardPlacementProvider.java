package com.emall.common.sharding;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import java.time.Duration;
import java.time.Instant;
import java.util.function.LongSupplier;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.web.client.RestClient;

public final class HttpVirtualShardPlacementProvider implements VirtualShardPlacementProvider {
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private final RestClient client;
    private final RestClient maintenance;
    private final StaticVirtualShardPlacementProvider fallback;
    private final String layoutSha256;
    private final long cacheTtl;
    private final long staleReadTtl;
    private final int virtualShardCount;
    private final LongSupplier ticker;
    private final ConcurrentMap<PlacementKey, CachedPlacement> cache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, CachedSnapshot> snapshots = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> proofGenerations = new ConcurrentHashMap<>();
    // Only migrated coordinates need a watermark. Cache eviction must not erase an
    // observed write fence.
    private final Map<String, Map<Integer, VirtualShardPlacement>> observed = new java.util.HashMap<>();

    public HttpVirtualShardPlacementProvider(RestClient.Builder builder, String endpoint, String operationsToken,
            StaticVirtualShardPlacementProvider fallback, Duration cacheTtl, Duration staleReadTtl) {
        this(builder, endpoint, operationsToken, fallback, cacheTtl, staleReadTtl,
                fallback.layout().virtualShardCount(), System::nanoTime);
    }

    public HttpVirtualShardPlacementProvider(RestClient.Builder builder, String endpoint, String operationsToken,
            StaticVirtualShardPlacementProvider fallback, Duration cacheTtl, Duration staleReadTtl,
            int virtualShardCount) {
        this(builder, endpoint, operationsToken, fallback, cacheTtl, staleReadTtl, virtualShardCount, System::nanoTime);
    }

    HttpVirtualShardPlacementProvider(RestClient.Builder builder, String endpoint, String operationsToken,
            StaticVirtualShardPlacementProvider fallback, Duration cacheTtl, Duration staleReadTtl,
            LongSupplier ticker) {
        this(builder, endpoint, operationsToken, fallback, cacheTtl, staleReadTtl,
                fallback.layout().virtualShardCount(), ticker);
    }

    HttpVirtualShardPlacementProvider(RestClient.Builder builder, String endpoint, String operationsToken,
            StaticVirtualShardPlacementProvider fallback, Duration cacheTtl, Duration staleReadTtl,
            int virtualShardCount, LongSupplier ticker) {
        this(builder, builder, endpoint, operationsToken, fallback, cacheTtl, staleReadTtl, virtualShardCount, ticker);
    }

    HttpVirtualShardPlacementProvider(RestClient.Builder builder, RestClient.Builder background, String endpoint,
            String operationsToken, StaticVirtualShardPlacementProvider fallback, Duration cacheTtl,
            Duration staleReadTtl, int virtualShardCount, LongSupplier ticker) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("virtual shard control endpoint must not be blank");
        }
        if (cacheTtl == null || cacheTtl.isNegative() || cacheTtl.isZero() || staleReadTtl == null
                || staleReadTtl.compareTo(cacheTtl) < 0) {
            throw new IllegalArgumentException("mapping cache and stale-read TTL values are invalid");
        }
        if (virtualShardCount <= 0 || Integer.bitCount(virtualShardCount) != 1) {
            throw new IllegalArgumentException("virtual shard count must be a positive power of two");
        }
        if (fallback.layout().virtualShardCount() != virtualShardCount) {
            throw new IllegalArgumentException("base layout count differs from client shard count");
        }
        this.layoutSha256 = fallback.layout().fingerprint();
        this.client = builder.clone().baseUrl(endpoint).defaultHeader(INTERNAL_TOKEN_HEADER, operationsToken)
                .defaultHeader(VerifiedShardDirectory.LAYOUT_HEADER, layoutSha256).build();
        this.maintenance = background.clone().baseUrl(endpoint).defaultHeader(INTERNAL_TOKEN_HEADER, operationsToken)
                .defaultHeader(VerifiedShardDirectory.LAYOUT_HEADER, layoutSha256).build();
        this.fallback = fallback;
        this.cacheTtl = cacheTtl.toNanos();
        this.staleReadTtl = staleReadTtl.toNanos();
        this.virtualShardCount = virtualShardCount;
        this.ticker = ticker;
    }

    @Override
    public VirtualShardPlacement resolve(String namespace, int virtualShard, ShardAccessMode accessMode) {
        PlacementKey key = new PlacementKey(namespace, virtualShard);
        long now = ticker.getAsLong();
        long generation = generation(namespace);
        CachedPlacement cached = cache.get(key);
        if (cached != null && cached.generation() == generation && cached.freshAt(now)) {
            return authorize(cached.placement(), accessMode);
        }
        try {
            var response = client.get()
                    .uri("/internal/virtual-shards/verified/{namespace}/{virtualShard}", namespace, virtualShard)
                    .retrieve().body(DirectoryResponse.class);
            var placements = verified(response, namespace, virtualShard);
            if (placements.size() > 1) {
                throw new IllegalStateException("expected at most one placement for the requested coordinate");
            }
            VirtualShardPlacement placement =
                    placements.isEmpty() ? fallback.resolve(namespace, virtualShard, accessMode) : placements.get(0);
            validate(key, placement);
            installPoint(key, placement, now, accessMode, generation);
            return authorize(placement, accessMode);
        } catch (BusinessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            rejectIfInvalidProof(namespace, generation, ex);
            if (accessMode == ShardAccessMode.READ && cached != null && cached.generation() == generation(namespace)
                    && cached == cache.get(key) && within(cached.refreshedAt(), ticker.getAsLong(), staleReadTtl)) {
                return cached.placement();
            }
            throw unavailable(ex);
        }
    }

    ShardBaseLayout layout() {
        return fallback.layout();
    }

    String layoutSha256() {
        return layoutSha256;
    }

    @Override
    public List<PhysicalShardPlacement> activePhysicalPlacements(String namespace, String logicalTable,
            ShardAccessMode accessMode) {
        long now = ticker.getAsLong();
        long generation = generation(namespace);
        CachedSnapshot cached = snapshots.get(namespace);
        if (cached != null && cached.generation() == generation && cached.freshAt(now)) {
            var result = merged(namespace, logicalTable, accessMode, cached);
            if (cached.generation() == generation(namespace) && cached == snapshots.get(namespace)
                    && within(cached.refreshedAt(), ticker.getAsLong(),
                            accessMode == ShardAccessMode.WRITE ? cacheTtl : staleReadTtl)) {
                return result;
            }
        }
        try {
            var response = maintenance.get().uri("/internal/virtual-shards/verified/{namespace}", namespace).retrieve()
                    .body(DirectoryResponse.class);
            List<VirtualShardPlacement> placements = verified(response, namespace, null);
            CachedSnapshot refreshed =
                    new CachedSnapshot(placements, now, cacheTtl, generation, new ConcurrentHashMap<>());
            List<PhysicalShardPlacement> merged = merged(namespace, logicalTable, accessMode, refreshed);
            installSnapshot(namespace, refreshed, accessMode);
            return merged;
        } catch (BusinessException ex) {
            throw ex;
        } catch (RuntimeException ex) {
            rejectIfInvalidProof(namespace, generation, ex);
            if (accessMode == ShardAccessMode.READ && cached != null && cached.generation() == generation(namespace)
                    && cached == snapshots.get(namespace)
                    && within(cached.refreshedAt(), ticker.getAsLong(), staleReadTtl)) {
                var result = merged(namespace, logicalTable, accessMode, cached);
                if (cached.generation() == generation(namespace) && cached == snapshots.get(namespace)
                        && within(cached.refreshedAt(), ticker.getAsLong(), staleReadTtl)) {
                    return result;
                }
            }
            throw unavailable(ex);
        }
    }

    @Override
    public synchronized void invalidate(String namespace, int virtualShard) {
        cache.remove(new PlacementKey(namespace, virtualShard));
        snapshots.remove(namespace);
    }

    private synchronized void installPoint(PlacementKey key, VirtualShardPlacement value, long start,
            ShardAccessMode mode, long generation) {
        requireGeneration(key.namespace(), generation);
        requireResponseFresh(mode, start);
        var known = observed.getOrDefault(key.namespace(), Map.of()).get(key.virtualShard());
        requireMonotone(known, value);
        if (value.mappingVersion() > 1 && !value.equals(known)) {
            observed.computeIfAbsent(key.namespace(), ignored -> new java.util.HashMap<>()).put(key.virtualShard(),
                    value);
            snapshots.remove(key.namespace());
        }
        cache.put(key, new CachedPlacement(value, start, cacheTtl, generation));
    }

    private synchronized void installSnapshot(String ns, CachedSnapshot next, ShardAccessMode mode) {
        requireGeneration(ns, next.generation());
        requireResponseFresh(mode, next.refreshedAt());
        var incoming = new java.util.HashMap<Integer, VirtualShardPlacement>();
        next.placements().forEach(value -> incoming.put(value.virtualShard(), value));
        observed.getOrDefault(ns, Map.of()).forEach((shard, known) -> requireMonotone(known, incoming.get(shard)));
        if (!incoming.isEmpty()) {
            observed.computeIfAbsent(ns, ignored -> new java.util.HashMap<>()).putAll(incoming);
        }
        next.placements().forEach(value -> cache.put(new PlacementKey(ns, value.virtualShard()),
                new CachedPlacement(value, next.refreshedAt(), cacheTtl, next.generation())));
        snapshots.put(ns, next);
    }

    private void requireMonotone(VirtualShardPlacement previous, VirtualShardPlacement next) {
        if (previous != null
                && (next == null || next.mappingVersion() < previous.mappingVersion() || next.epoch() < previous.epoch()
                        || next.mappingVersion() == previous.mappingVersion() && !next.equals(previous))) {
            throw unavailable(new IllegalStateException("verified response contradicts an observed shard revision"));
        }
    }

    private long generation(String namespace) {
        return proofGenerations.getOrDefault(namespace, 0L);
    }

    private void requireGeneration(String ns, long requested) {
        if (generation(ns) != requested) {
            throw unavailable(new IllegalStateException("layout proof was revoked while the request was in flight"));
        }
    }

    private void rejectIfInvalidProof(String ns, long requested, RuntimeException failure) {
        boolean denied = failure instanceof org.springframework.web.client.HttpClientErrorException response
                && deniesProof(response.getStatusCode().value());
        if (denied || failure instanceof InvalidLayoutProof) {
            synchronized (this) {
                if (generation(ns) == requested) {
                    proofGenerations.put(ns, requested + 1);
                    snapshots.remove(ns);
                }
            }
            throw unavailable(failure);
        }
    }

    private static boolean deniesProof(int status) {
        return switch (status) {
            case 400, 401, 403, 404, 409, 410 -> true;
            default -> false;
        };
    }

    private static final class InvalidLayoutProof extends RuntimeException {
        InvalidLayoutProof(String message) {
            super(message);
        }
    }

    private List<PhysicalShardPlacement> merged(String namespace, String table, ShardAccessMode mode,
            CachedSnapshot snapshot) {
        return snapshot.compiled().computeIfAbsent(new ScanKey(table, mode),
                ignored -> merge(namespace, table, mode, snapshot.placements()));
    }

    private List<PhysicalShardPlacement> merge(String namespace, String logicalTable, ShardAccessMode accessMode,
            List<VirtualShardPlacement> overrides) {
        Map<Integer, VirtualShardPlacement> overridesByShard = new LinkedHashMap<>();
        for (VirtualShardPlacement override : overrides) {
            validate(new PlacementKey(namespace, override.virtualShard()), override);
            if (override.virtualShard() >= virtualShardCount
                    || overridesByShard.put(override.virtualShard(), override) != null) {
                throw new IllegalStateException("invalid or duplicate virtual shard in snapshot");
            }
        }
        Map<String, PhysicalShardPlacement> active = new LinkedHashMap<>();
        var fenced = new java.util.HashSet<String>();
        for (int virtualShard = 0; virtualShard < virtualShardCount; virtualShard++) {
            VirtualShardPlacement override = overridesByShard.get(virtualShard);
            VirtualShardPlacement placement =
                    override == null ? fallback.resolve(namespace, virtualShard, accessMode) : override;
            if (accessMode == ShardAccessMode.WRITE && !placement.state().writeAllowed()) {
                fenced.add(placement.primary().identity(logicalTable));
                if (placement.migrationTarget() != null) {
                    fenced.add(placement.migrationTarget().identity(logicalTable));
                }
            }
            active.put(placement.primary().identity(logicalTable), placement.primary());
        }
        active.keySet().removeAll(fenced);
        return List.copyOf(active.values());
    }

    private VirtualShardPlacement authorize(VirtualShardPlacement placement, ShardAccessMode accessMode) {
        if (accessMode == ShardAccessMode.WRITE) {
            placement.requireWriteAllowed();
        }
        return placement;
    }

    private static boolean within(long start, long now, long budget) {
        long elapsed = now - start;
        return elapsed >= 0 && elapsed < budget;
    }

    private void requireResponseFresh(ShardAccessMode mode, long requestedAt) {
        if (!within(requestedAt, ticker.getAsLong(), mode == ShardAccessMode.WRITE ? cacheTtl : staleReadTtl)) {
            throw new IllegalStateException("mapping expired while the directory request was in flight");
        }
    }

    private void validate(PlacementKey key, VirtualShardPlacement placement) {
        if (!key.namespace().equals(placement.namespace()) || key.virtualShard() != placement.virtualShard()) {
            throw new IllegalStateException("virtual shard control plane returned mismatched placement coordinates");
        }
    }

    private BusinessException unavailable(RuntimeException cause) {
        BusinessException exception = new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                "virtual shard mapping control plane is unavailable");
        exception.initCause(cause);
        return exception;
    }

    private record PlacementKey(String namespace, int virtualShard) {
    }

    private record CachedPlacement(VirtualShardPlacement placement, long refreshedAt, long ttl, long generation) {
        private boolean freshAt(long now) {
            return within(refreshedAt, now, ttl);
        }
    }

    private record ScanKey(String table, ShardAccessMode mode) {
    }

    private record CachedSnapshot(List<VirtualShardPlacement> placements, long refreshedAt, long ttl, long generation,
            ConcurrentMap<ScanKey, List<PhysicalShardPlacement>> compiled) {
        private boolean freshAt(long now) {
            return within(refreshedAt, now, ttl);
        }
    }

    private List<VirtualShardPlacement> verified(DirectoryResponse response, String namespace, Integer shard) {
        var view = response == null || !response.success() ? null : response.data();
        if (view == null || !namespace.equals(view.namespace()) || view.virtualShardCount() != virtualShardCount
                || !java.util.Objects.equals(shard, view.requestedShard())) {
            throw new InvalidLayoutProof("missing or mismatched verified directory response");
        }
        if (!layoutSha256.equals(view.layoutSha256())) {
            throw new InvalidLayoutProof("verified base layout differs from the local writer");
        }
        if (view.overrides().stream().anyMatch(p -> p.mappingVersion() < 2)) {
            throw unavailable(new IllegalStateException("a migration override cannot use the base layout revision"));
        }
        return view.overrides();
    }

    private record DirectoryResponse(boolean success, String code, String message, VerifiedShardDirectory data,
            Instant timestamp) {
    }
}
