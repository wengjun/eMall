package com.emall.common.sharding;

import java.time.Instant;
import java.util.Optional;

public interface ShardRouteDirectory {
    enum WriteMode {
        REPLACE,
        UNIQUE,
        RESERVE,
        PUBLISH
    }

    Optional<ShardRouteRecord> resolve(String namespace, String lookupHash);

    ShardRouteRecord bind(String namespace, String lookupHash, long shardKey, Instant expiresAt, boolean unique);

    /** Merge a committed business row without shortening a newer reservation. */
    ShardRouteRecord publish(String namespace, String lookupHash, long shardKey, Instant expiresAt);

    Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected, Instant expiresAt);

    ShardRouteRecord reserveIfAbsent(String namespace, String lookupHash, long shardKey, Instant expiresAt);

    default boolean removeIfOwned(String namespace, String lookupHash, long shardKey) {
        return removeIfOwned(namespace, lookupHash, shardKey, null);
    }

    boolean removeIfOwned(String namespace, String lookupHash, long shardKey, Long expectedVersion);

    boolean releaseErasedMobile(String lookupHash, long erasedUserId);

    ShardRoutePage scan(String cursor, int limit);
}
