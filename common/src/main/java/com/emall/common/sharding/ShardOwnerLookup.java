package com.emall.common.sharding;

import java.util.Objects;

public record ShardOwnerLookup(String namespace, String lookupHash, Outcome outcome, ShardRouteRecord route) {
    public enum Outcome {
        PRESENT,
        ABSENT
    }

    public ShardOwnerLookup {
        Objects.requireNonNull(namespace);
        Objects.requireNonNull(lookupHash);
        Objects.requireNonNull(outcome);
        if ((outcome == Outcome.PRESENT) != (route != null)
                || route != null && (!namespace.equals(route.namespace()) || !lookupHash.equals(route.lookupHash())
                        || route.version() < 1 || route.createdAt() == null || route.updatedAt() == null)) {
            throw new IllegalArgumentException("inconsistent route lookup");
        }
    }
}
