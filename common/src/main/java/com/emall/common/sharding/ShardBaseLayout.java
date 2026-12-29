package com.emall.common.sharding;

import java.io.DataOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

public record ShardBaseLayout(int virtualShardCount, ShardRoutingProperties.KeyHash keyHash, String databasePrefix,
        int databaseShardCount, String defaultRegionId, String defaultCellId, Map<Integer, String> shardCells,
        Map<String, Table> tables) {
    public record Table(String tablePrefix, int tableShardCount) {
    }

    public ShardBaseLayout {
        if (virtualShardCount <= 0 || Integer.bitCount(virtualShardCount) != 1 || virtualShardCount > 65536) {
            throw new IllegalStateException("virtual shard count must be a positive power of two up to 65536");
        }
        if (databaseShardCount <= 0 || virtualShardCount % databaseShardCount != 0) {
            throw new IllegalStateException("virtual shard count must be divisible by physical slots for databases");
        }
        Objects.requireNonNull(keyHash, "key hash is required");
        requireName(databasePrefix);
        requireName(defaultRegionId);
        requireName(defaultCellId);
        shardCells = Map.copyOf(shardCells);
        shardCells.forEach((shard, cell) -> {
            if (shard < 0 || shard >= virtualShardCount) {
                throw new IllegalArgumentException("cell assignment outside shard range");
            }
            requireName(cell);
        });
        tables = Collections.unmodifiableMap(new TreeMap<>(tables));
        tables.forEach((name, table) -> {
            requireName(name);
            requireName(table.tablePrefix());
            if (table.tableShardCount() <= 0
                    || virtualShardCount % ((long) databaseShardCount * table.tableShardCount()) != 0) {
                throw new IllegalStateException("virtual shard count must be divisible by physical slots for " + name);
            }
        });
    }

    private static void requireName(String name) {
        if (name == null || name.isBlank() || name.length() > 128) {
            throw new IllegalArgumentException("missing or oversized layout identifier");
        }
    }

    public static ShardBaseLayout capture(ShardRoutingProperties properties) {
        var tables = new TreeMap<String, Table>();
        properties.getTables()
                .forEach((name, rule) -> tables.put(name, new Table(rule.getTablePrefix(), rule.getTableShardCount())));
        return new ShardBaseLayout(properties.getVirtualShardCount(), properties.getKeyHash(),
                properties.getDatabasePrefix(), properties.getDatabaseShardCount(), properties.getDefaultRegionId(),
                properties.getDefaultCellId(), properties.getShardCells(), tables);
    }

    public int virtualShard(long businessKey) {
        return ShardRoutingProperties.virtualShard(businessKey, keyHash, virtualShardCount);
    }

    public PhysicalShardPlacement placement(int shard) {
        if (shard < 0 || shard >= virtualShardCount) {
            throw new IllegalArgumentException("virtual shard is outside the configured range");
        }
        int db = shard % databaseShardCount;
        Map<String, String> physical = new LinkedHashMap<>();
        tables.forEach((table, rule) -> physical.put(table, name(rule.tablePrefix(), rule.tableShardCount(),
                (shard / databaseShardCount) % rule.tableShardCount())));
        return new PhysicalShardPlacement(name(databasePrefix, databaseShardCount, db), db, defaultRegionId,
                shardCells.getOrDefault(shard, defaultCellId), physical);
    }

    private static String name(String prefix, int slots, int slot) {
        return slots == 1 ? prefix : prefix + (slot < 10 ? "_0" : "_") + slot;
    }

    public String fingerprint() {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), digest))) {
                // Length-prefixed fields in stable shard/table order; bind actual destinations,
                // not just slot counts.
                out.writeUTF("emall-shard-layout-v1");
                out.writeUTF(keyHash.name());
                out.writeInt(virtualShardCount);
                for (long key : new long[]{Long.MIN_VALUE, -1, 0, 1, 4096, 123456789L, Long.MAX_VALUE}) {
                    out.writeInt(ShardRoutingProperties.virtualShard(key, keyHash, virtualShardCount));
                }
                out.writeInt(tables.size());
                for (var table : tables.keySet()) {
                    out.writeUTF(table);
                }
                for (int i = 0; i < virtualShardCount; i++) {
                    var row = placement(i);
                    out.writeUTF(row.databaseName());
                    out.writeInt(row.databaseIndex());
                    out.writeUTF(row.regionId());
                    out.writeUTF(row.cellId());
                    for (var table : tables.keySet()) {
                        out.writeUTF(row.resolveTableName(table));
                    }
                }
            }
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException | IOException e) {
            throw new IllegalStateException("cannot compute shard layout fingerprint", e);
        }
    }
}
