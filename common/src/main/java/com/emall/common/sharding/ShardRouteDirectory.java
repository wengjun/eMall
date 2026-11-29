package com.emall.common.sharding;

import java.time.Instant;
import java.util.Optional;

public interface ShardRouteDirectory {
    Optional<ShardRouteRecord> resolve(String namespace, String lookupHash);

    ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt, boolean unique);

    Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected, Instant expiresAt);

    ShardRouteRecord reserveIfAbsent(String namespace, String lookupHash, long shardKey, Instant expiresAt);

    default boolean removeIfOwned(String namespace, String lookupHash, long shardKey) {
        return removeIfOwned(namespace, lookupHash, shardKey, null);
    }

    boolean removeIfOwned(String namespace, String lookupHash, long shardKey, Long expectedVersion);

    boolean releaseErasedMobile(String lookupHash, long erasedUserId);

    ShardRoutePage scan(String cursor, int limit);
}
