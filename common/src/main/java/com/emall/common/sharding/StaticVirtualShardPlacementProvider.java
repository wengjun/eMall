package com.emall.common.sharding;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public final class StaticVirtualShardPlacementProvider implements VirtualShardPlacementProvider {
    private final ShardBaseLayout layout;
    private final Clock clock;
    private final Map<String, List<PhysicalShardPlacement>> scanPlacements =
            new java.util.concurrent.ConcurrentHashMap<>();

    public StaticVirtualShardPlacementProvider(ShardRoutingProperties properties) {
        this(properties, Clock.systemUTC());
    }

    StaticVirtualShardPlacementProvider(ShardRoutingProperties properties, Clock clock) {
        this.layout = ShardBaseLayout.capture(properties);
        this.clock = clock;
    }

    ShardBaseLayout layout() {
        return layout;
    }

    @Override
    public VirtualShardPlacement resolve(String namespace, int virtualShard, ShardAccessMode accessMode) {
        PhysicalShardPlacement primary = layout.placement(virtualShard);
        return new VirtualShardPlacement(namespace, virtualShard, 1L, 1L, ShardMigrationState.STABLE, primary, null,
                null, clock.instant());
    }

    @Override
    public List<PhysicalShardPlacement> activePhysicalPlacements(String namespace, String logicalTable,
            ShardAccessMode accessMode) {
        return scanPlacements.computeIfAbsent(logicalTable, this::compilePlacements);
    }

    private List<PhysicalShardPlacement> compilePlacements(String logicalTable) {
        Map<String, PhysicalShardPlacement> placements = new LinkedHashMap<>();
        for (int virtualShard = 0; virtualShard < layout.virtualShardCount(); virtualShard++) {
            PhysicalShardPlacement placement = layout.placement(virtualShard);
            placements.putIfAbsent(placement.identity(logicalTable), placement);
        }
        return List.copyOf(placements.values());
    }

}
