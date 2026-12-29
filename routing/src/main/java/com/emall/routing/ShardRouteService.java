package com.emall.routing;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.WorkerWindowAuthority.Window;
import com.emall.common.sharding.ShardRoutePage;
import com.emall.common.sharding.ShardRouteDirectory;
import com.emall.common.sharding.ShardRouteRecord;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

@Service
public class ShardRouteService implements ShardRouteDirectory {
    private static final int MAXIMUM_CAS_ATTEMPTS = 8;
    private final ShardRouteMapper mapper;
    private final Clock clock;

    @Autowired
    public ShardRouteService(ShardRouteMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    ShardRouteService(ShardRouteMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Transactional
    public void reserveWorkerWindow(Window window) {
        long now = clock.millis();
        if (window.startMillis() < now - 5_000 || window.startMillis() > now + 5_000 || window.endMillis() <= now) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "Worker window is expired or outside clock tolerance");
        }
        if (mapper.reserveWorkerWindow(window.workerId(), window.holder().toString(), window.startMillis(),
                window.endMillis()) != 1) {
            throw new BusinessException(ErrorCode.CONFLICT, "Worker window is unavailable");
        }
    }

    @Transactional
    @Override
    public Optional<ShardRouteRecord> resolve(String namespace, String lookupHash) {
        return storedRoute(namespace, lookupHash).filter(route -> !route.expired(clock.instant()));
    }

    Optional<ShardRouteRecord> storedRoute(String namespace, String lookupHash) {
        validate(namespace, lookupHash);
        return Optional.ofNullable(observed(routeId(namespace, lookupHash))).map(this::toDomain);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void insertMissingRequest(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        validate(namespace, lookupHash);
        Instant now = databasePrecision(clock.instant());
        Instant expiry = databasePrecision(expiresAt);
        if (expiry == null || !expiry.isAfter(now)) {
            throw new BusinessException(ErrorCode.CONFLICT, "request expired during import");
        }
        // Recovery must not reuse a tombstone inserted between inspection and
        // insertion.
        var row = entity(routeId(namespace, lookupHash), namespace, lookupHash, shardKey, 1L, expiry, now, now);
        try {
            if (mapper.insert(row) != 1) {
                throw new BusinessException(ErrorCode.CONFLICT, "request insertion was not acknowledged");
            }
        } catch (DuplicateKeyException ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "request already exists; repeat the migration check");
        }
    }

    // A failed CAS or duplicate insert must see the winning revision on the next
    // attempt.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    @Override
    public ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            boolean unique) {
        return bind(namespace, lookupHash, shardKey, expiresAt, unique ? WriteMode.UNIQUE : WriteMode.REPLACE);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @Override
    public ShardRouteRecord publish(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        return bind(namespace, lookupHash, shardKey, expiresAt, WriteMode.PUBLISH);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    @Override
    public ShardRouteRecord reserveIfAbsent(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        if (expiresAt == null || !expiresAt.isAfter(clock.instant())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "route reservation must have a future expiry");
        }
        return bind(namespace, lookupHash, shardKey, expiresAt, WriteMode.RESERVE);
    }

    private ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            WriteMode mode) {
        validate(namespace, lookupHash);
        if ("user-mobile".equals(namespace)) {
            if (mobileOwnerErased(shardKey)) {
                throw new BusinessException(ErrorCode.CONFLICT, "erased account cannot acquire a mobile route");
            }
            if (mode == WriteMode.REPLACE) {
                mode = WriteMode.UNIQUE;
            }
        }
        Instant normalizedExpiration = databasePrecision(expiresAt);
        String routeId = routeId(namespace, lookupHash);
        for (int attempt = 0; attempt < MAXIMUM_CAS_ATTEMPTS; attempt++) {
            ShardRouteEntity current = observed(routeId);
            if (mode == WriteMode.PUBLISH && normalizedExpiration != null
                    && !normalizedExpiration.isAfter(clock.instant())) {
                throw new BusinessException(ErrorCode.CONFLICT, "committed route already expired");
            }
            if (current == null) {
                Instant now = databasePrecision(clock.instant());
                ShardRouteEntity created =
                        entity(routeId, namespace, lookupHash, shardKey, 1L, normalizedExpiration, now, now);
                try {
                    mapper.insert(created);
                    return toDomain(created);
                } catch (DuplicateKeyException ignored) {
                    continue;
                }
            }
            if (!expired(current)) {
                if (mode == WriteMode.RESERVE || mode != WriteMode.REPLACE && current.getShardKey() != shardKey) {
                    throw new BusinessException(ErrorCode.CONFLICT,
                            "global route key already belongs to another entity");
                }
                if (mode == WriteMode.PUBLISH && toDomain(current).covers(normalizedExpiration)) {
                    return toDomain(current);
                }
            }
            Instant now = databasePrecision(clock.instant());
            long nextVersion = current.getRouteVersion() + 1;
            int updated = mapper.update(null,
                    new UpdateWrapper<ShardRouteEntity>().set("shard_key", shardKey).set("route_version", nextVersion)
                            .set("expires_at", databaseTime(normalizedExpiration)).set("updated_at", databaseTime(now))
                            .eq("route_id", routeId).eq("route_version", current.getRouteVersion()));
            if (updated == 1) {
                return new ShardRouteRecord(namespace, lookupHash, shardKey, nextVersion, normalizedExpiration,
                        domainTime(current.getCreatedAt()), now);
            }
        }
        throw new BusinessException(ErrorCode.CONFLICT, "global route changed too frequently; retry the operation");
    }

    @Transactional
    @Override
    public Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected, Instant expiresAt) {
        validate(expected.namespace(), expected.lookupHash());
        if (expected.version() <= 0 || expected.createdAt() == null || expected.updatedAt() == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "route revision is required");
        }
        if ("user-mobile".equals(expected.namespace()) && mobileOwnerErased(expected.shardKey())) {
            return Optional.empty();
        }
        Instant now = databasePrecision(clock.instant());
        Instant expiration = databasePrecision(expiresAt);
        long version = Math.incrementExact(expected.version());
        var update = new UpdateWrapper<ShardRouteEntity>().set("expires_at", databaseTime(expiration))
                .set("route_version", version).set("updated_at", databaseTime(now))
                .eq("route_id", routeId(expected.namespace(), expected.lookupHash()))
                .eq("shard_key", expected.shardKey()).eq("route_version", expected.version())
                .eq("created_at", databaseTime(expected.createdAt()))
                .eq("updated_at", databaseTime(expected.updatedAt()));
        if (expected.expiresAt() == null) {
            update.isNull("expires_at");
        } else {
            update.eq("expires_at", databaseTime(expected.expiresAt())).gt("expires_at", databaseTime(now));
        }
        return mapper.update(null, update) == 1
                ? Optional.of(new ShardRouteRecord(expected.namespace(), expected.lookupHash(), expected.shardKey(),
                        version, expiration, expected.createdAt(), now))
                : Optional.empty();
    }

    @Transactional
    @Override
    public boolean removeIfOwned(String namespace, String lookupHash, long shardKey, Long expectedVersion) {
        validate(namespace, lookupHash);
        QueryWrapper<ShardRouteEntity> query = new QueryWrapper<ShardRouteEntity>()
                .eq("route_id", routeId(namespace, lookupHash)).eq("shard_key", shardKey);
        if (expectedVersion != null) {
            query.eq("route_version", expectedVersion);
        }
        return mapper.delete(query) == 1;
    }

    @Transactional
    @Override
    public boolean releaseErasedMobile(String lookupHash, long erasedUserId) {
        validate("user-mobile", lookupHash);
        mapper.revokeMobileOwner(erasedUserId);
        var now = databaseTime(databasePrecision(clock.instant()));
        return mapper.update(null,
                new UpdateWrapper<ShardRouteEntity>()
                        .setSql("expires_at = created_at, route_version = route_version + 1").set("updated_at", now)
                        .eq("route_id", routeId("user-mobile", lookupHash)).eq("shard_key", erasedUserId)
                        .and(active -> active.isNull("expires_at").or().gt("expires_at", now))) == 1;
    }

    private boolean mobileOwnerErased(long owner) {
        // Create or lock the same row that erasure revokes, even before the first
        // grant.
        mapper.lockMobileOwner(owner);
        return mapper.mobileOwnerErased(owner);
    }

    @Transactional
    @Override
    public ShardRoutePage scan(String cursor, int limit) {
        int boundedLimit = Math.max(1, Math.min(limit, 1000));
        LocalDateTime now = databaseTime(clock.instant());
        var rows = mapper.observePage(cursor == null || cursor.isBlank() ? null : cursor, now, boundedLimit + 1);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "route scan requires a writable database");
        }
        rows.forEach(this::requireWriter);
        if (rows.get(0).getRouteId() == null) {
            return new ShardRoutePage(List.of(), null);
        }
        boolean hasMore = rows.size() > boundedLimit;
        var page = hasMore ? rows.subList(0, boundedLimit) : rows;
        String nextCursor = hasMore ? page.get(page.size() - 1).getRouteId() : null;
        return new ShardRoutePage(page.stream().map(this::toDomain).toList(), nextCursor);
    }

    private ShardRouteEntity observed(String id) {
        var observation = mapper.observe(id);
        requireWriter(observation);
        return observation.getRouteId() == null ? null : observation;
    }

    private void requireWriter(ShardRouteMapper.RouteObservation observation) {
        if (observation == null || !Boolean.TRUE.equals(observation.getWritable())) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "route lookup requires a writable database");
        }
    }

    private ShardRouteEntity entity(String routeId, String namespace, String lookupHash, long shardKey, long version,
            Instant expiresAt, Instant createdAt, Instant updatedAt) {
        ShardRouteEntity entity = new ShardRouteEntity();
        entity.setRouteId(routeId);
        entity.setNamespace(namespace);
        entity.setLookupHash(lookupHash);
        entity.setShardKey(shardKey);
        entity.setRouteVersion(version);
        entity.setExpiresAt(databaseTime(expiresAt));
        entity.setCreatedAt(databaseTime(createdAt));
        entity.setUpdatedAt(databaseTime(updatedAt));
        return entity;
    }

    private ShardRouteRecord toDomain(ShardRouteEntity entity) {
        return new ShardRouteRecord(entity.getNamespace(), entity.getLookupHash(), entity.getShardKey(),
                entity.getRouteVersion(), domainTime(entity.getExpiresAt()), domainTime(entity.getCreatedAt()),
                domainTime(entity.getUpdatedAt()));
    }

    private boolean expired(ShardRouteEntity entity) {
        return entity.getExpiresAt() != null && !domainTime(entity.getExpiresAt()).isAfter(clock.instant());
    }

    private void validate(String namespace, String lookupHash) {
        if (namespace == null || !namespace.matches("[a-z0-9-]{1,64}")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "route namespace is invalid");
        }
        if (lookupHash == null || !lookupHash.matches("[a-f0-9]{64}")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "route lookup hash is invalid");
        }
    }

    private String routeId(String namespace, String lookupHash) {
        return namespace + ':' + lookupHash;
    }

    private LocalDateTime databaseTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private Instant domainTime(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }

    private Instant databasePrecision(Instant value) {
        return value == null ? null : value.truncatedTo(ChronoUnit.MICROS);
    }
}
