package com.emall.common.sharding;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import java.time.Instant;
import java.util.Optional;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

public class HttpShardRouteDirectory implements ShardRouteDirectory {
    private static final String INTERNAL_TOKEN_HEADER = "X-Internal-Token";
    private final RestClient client;
    private final RestClient maintenance;

    public HttpShardRouteDirectory(RestClient.Builder builder, String endpoint, String internalOperationKey) {
        this(builder, builder, endpoint, internalOperationKey);
    }

    HttpShardRouteDirectory(RestClient.Builder builder, RestClient.Builder background, String endpoint,
            String internalOperationKey) {
        if (endpoint == null || endpoint.isBlank()) {
            throw new IllegalArgumentException("route directory endpoint must not be blank");
        }
        this.client =
                builder.clone().baseUrl(endpoint).defaultHeader(INTERNAL_TOKEN_HEADER, internalOperationKey).build();
        this.maintenance =
                background.clone().baseUrl(endpoint).defaultHeader(INTERNAL_TOKEN_HEADER, internalOperationKey).build();
    }

    @Override
    public Optional<ShardRouteRecord> resolve(String namespace, String lookupHash) {
        try {
            var response =
                    client.get().uri("/internal/shard-routes/{namespace}/{lookupHash}/owner", namespace, lookupHash)
                            .retrieve().body(LookupResponse.class);
            var lookup = response == null || !response.success() ? null : response.data();
            if (lookup == null || !namespace.equals(lookup.namespace()) || !lookupHash.equals(lookup.lookupHash())) {
                throw new IllegalStateException("route directory returned an invalid lookup");
            }
            return Optional.ofNullable(lookup.route());
        } catch (HttpClientErrorException.BadRequest ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "persistent shard route request is invalid");
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt,
            boolean unique) {
        return put(namespace, lookupHash, shardKey, expiresAt, unique, false);
    }

    @Override
    public ShardRouteRecord publish(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        return put(namespace, lookupHash, shardKey, expiresAt, true, true);
    }

    private ShardRouteRecord put(String namespace, String lookupHash, long shardKey, Instant expiresAt, boolean unique,
            boolean publication) {
        try {
            String path = "/internal/shard-routes/{namespace}/{lookupHash}" + (publication ? "/publication" : "");
            RouteResponse response = client.put().uri(path, namespace, lookupHash)
                    .body(new BindRouteRequest(shardKey, expiresAt, unique)).retrieve().body(RouteResponse.class);
            return confirmed(response, namespace, lookupHash, shardKey, expiresAt, publication);
        } catch (HttpClientErrorException.Conflict ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "global route key already belongs to another entity");
        } catch (HttpClientErrorException.BadRequest ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "persistent shard route request is invalid");
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public ShardRouteRecord reserveIfAbsent(String namespace, String lookupHash, long shardKey, Instant expiresAt) {
        try {
            var response =
                    client.post().uri("/internal/shard-routes/{namespace}/{hash}/reservation", namespace, lookupHash)
                            .body(new BindRouteRequest(shardKey, expiresAt, true)).retrieve().body(RouteResponse.class);
            return confirmed(response, namespace, lookupHash, shardKey, expiresAt);
        } catch (HttpClientErrorException.Conflict ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "global route changed before reservation");
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected, Instant expiresAt) {
        try {
            RouteResponse response = client.put()
                    .uri("/internal/shard-routes/{namespace}/{lookupHash}/expiry", expected.namespace(),
                            expected.lookupHash())
                    .body(new ChangeExpiryRequest(expected, expiresAt)).retrieve().body(RouteResponse.class);
            var record =
                    confirmed(response, expected.namespace(), expected.lookupHash(), expected.shardKey(), expiresAt);
            if (record.version() != Math.incrementExact(expected.version())) {
                throw new IllegalStateException("route directory returned an invalid revision");
            }
            return Optional.of(record);
        } catch (HttpClientErrorException.Conflict ex) {
            return Optional.empty();
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public boolean removeIfOwned(String namespace, String lookupHash, long shardKey, Long expectedVersion) {
        try {
            BooleanResponse response = client.delete().uri(builder -> {
                var uri = builder.path("/internal/shard-routes/{namespace}/{lookupHash}").queryParam("shardKey",
                        shardKey);
                if (expectedVersion != null) {
                    uri.queryParam("expectedVersion", expectedVersion);
                }
                return uri.build(namespace, lookupHash);
            }).retrieve().body(BooleanResponse.class);
            if (response == null || !response.success() || response.data() == null) {
                throw new IllegalStateException("conditional removal was not acknowledged");
            }
            return response.data();
        } catch (HttpClientErrorException.Conflict ex) {
            throw new BusinessException(ErrorCode.CONFLICT, "global route changed before it could be removed");
        } catch (HttpClientErrorException.BadRequest ex) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "persistent shard route request is invalid");
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public boolean releaseErasedMobile(String lookupHash, long erasedUserId) {
        try {
            var response = maintenance.post()
                    .uri("/internal/shard-routes/user-mobile/{hash}/revoke?owner={owner}", lookupHash, erasedUserId)
                    .retrieve().body(MobileRevocationResponse.class);
            var receipt = response == null || !response.success() ? null : response.data();
            if (receipt == null || receipt.owner() == null || receipt.owner() != erasedUserId
                    || !lookupHash.equals(receipt.lookupHash()) || receipt.released() == null) {
                throw new IllegalStateException("mobile owner revocation was not acknowledged");
            }
            return receipt.released();
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    @Override
    public ShardRoutePage scan(String cursor, int limit) {
        try {
            PageResponse response = maintenance.get().uri(builder -> {
                var uri = builder.path("/internal/shard-routes").queryParam("limit", limit);
                if (cursor != null && !cursor.isBlank()) {
                    uri.queryParam("cursor", cursor);
                }
                return uri.build();
            }).retrieve().body(PageResponse.class);
            if (response == null || !response.success() || response.data() == null) {
                throw new IllegalStateException("directory scan was not acknowledged");
            }
            return response.data();
        } catch (RuntimeException ex) {
            throw unavailable(ex);
        }
    }

    private ShardRouteRecord confirmed(RouteResponse response, String namespace, String hash, long owner,
            Instant expiry) {
        return confirmed(response, namespace, hash, owner, expiry, false);
    }

    private ShardRouteRecord confirmed(RouteResponse response, String namespace, String hash, long owner,
            Instant expiry, boolean publication) {
        var record = response == null || !response.success() ? null : response.data();
        Instant normalized = expiry == null ? null : expiry.truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (record == null || !namespace.equals(record.namespace()) || !hash.equals(record.lookupHash())
                || record.shardKey() != owner || record.version() < 1 || record.createdAt() == null
                || record.updatedAt() == null
                || !(publication
                        ? record.covers(normalized)
                        : java.util.Objects.equals(normalized, record.expiresAt()))) {
            throw new IllegalStateException("route directory did not confirm the requested binding");
        }
        return record;
    }

    private record LookupResponse(boolean success, String code, String message, ShardOwnerLookup data,
            Instant timestamp) {
    }

    private BusinessException unavailable(RuntimeException cause) {
        BusinessException exception = new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                "persistent shard route directory is unavailable");
        exception.initCause(cause);
        return exception;
    }

    public record BindRouteRequest(long shardKey, Instant expiresAt, boolean unique) {
    }

    public record ChangeExpiryRequest(ShardRouteRecord expected, Instant expiresAt) {
    }

    private record RouteResponse(boolean success, String code, String message, ShardRouteRecord data,
            Instant timestamp) {
    }

    private record BooleanResponse(boolean success, String code, String message, Boolean data, Instant timestamp) {
    }

    public record MobileRevocationReceipt(Long owner, String lookupHash, Boolean released) {
    }

    private record MobileRevocationResponse(boolean success, MobileRevocationReceipt data) {
    }

    private record PageResponse(boolean success, String code, String message, ShardRoutePage data, Instant timestamp) {
    }
}
