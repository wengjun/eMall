package com.emall.common.sharding;

import java.util.List;

/**
 * A successful response certifies that omitted coordinates use their original
 * static placement.
 */
public record VerifiedShardDirectory(String namespace, int virtualShardCount, Integer requestedShard,
        String layoutSha256, List<VirtualShardPlacement> overrides) {
    public static final String LAYOUT_HEADER = "X-Shard-Layout-Sha256";
    public VerifiedShardDirectory {
        overrides = List.copyOf(overrides);
    }
}
