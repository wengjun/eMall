package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;
import static com.emall.routing.MySqlShardSwitchVerifier.requireTime;

import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

// The directory changes first. Both writers remain frozen until the new primary is confirmed.
final class SharedShardHandoff {
    enum Action {
        ACTIVATE,
        REPLAY,
        FREEZE,
        RETIRE;

        boolean allowed(ShardMigrationState phase) {
            return switch (this) {
                case ACTIVATE -> phase == ShardMigrationState.OBSERVING || phase == ShardMigrationState.ROLLED_BACK;
                case REPLAY -> phase == ShardMigrationState.OBSERVING || phase == ShardMigrationState.ROLLBACK_PENDING;
                case FREEZE -> phase == ShardMigrationState.ROLLBACK_PENDING;
                case RETIRE -> phase == ShardMigrationState.STABLE || phase == ShardMigrationState.ROLLED_BACK;
            };
        }
    }

    private final VirtualShardPlacement migration;
    private final ShardBaseLayout layout;
    private final Endpoint primary;
    private final Endpoint other;
    private final SharedShardFence active;
    private final SharedShardFence standby;
    private final SharedShardFence imported;
    private final int maxRows;
    private final int segmentRows;

    SharedShardHandoff(VirtualShardPlacement migration, ShardBaseLayout layout, Endpoint primary, Endpoint other,
            int maxRows, int segmentRows) {
        this.migration = migration;
        this.layout = layout;
        this.primary = primary;
        this.other = other;
        this.maxRows = maxRows;
        this.segmentRows = segmentRows;
        int swaps = switch (migration.state()) {
            case CUTOVER_PENDING -> 0;
            case OBSERVING, ROLLBACK_PENDING, CLEANUP, STABLE -> 1;
            case ROLLED_BACK -> 2;
            default -> throw conflict("invalid shared handoff phase");
        };
        if (primary.serverUuid().equals(other.serverUuid()) || migration.epoch() <= swaps
                || !migration.primary().equals(primary.placement())
                || migration.migrationTarget() != null && !other.placement().equals(migration.migrationTarget())) {
            throw conflict("invalid shared handoff endpoints or epoch");
        }
        // Trigger definitions retain the original epoch and roles in both directions.
        var left = swaps == 1 ? other : primary;
        var right = swaps == 1 ? primary : other;
        var original = new VirtualShardPlacement(migration.namespace(), migration.virtualShard(),
                migration.mappingVersion(), migration.epoch() - swaps, migration.state(), left.placement(),
                right.placement(), migration.cutoverNotBefore(), migration.updatedAt(), migration.migrationId());
        var source = new SharedShardFence(left, original, layout);
        imported = SharedShardFence.destination(right, original, layout);
        active = swaps == 1 ? imported : source;
        standby = swaps == 1 ? source : imported;
    }

    SharedShardCopy.Result run(Action action, Runnable verifyDirectory) throws SQLException {
        if (!action.allowed(migration.state())) {
            throw conflict("handoff action does not match the migration phase");
        }
        return switch (action) {
            case REPLAY -> new SharedShardCopy(migration, layout, other, active, standby, maxRows, segmentRows)
                    .reverse(verifyDirectory);
            case FREEZE -> new SharedShardCopy.Result(active.freezeDestination(verifyDirectory), 0, 0);
            case RETIRE -> {
                verifyWriter(true, verifyDirectory);
                yield new SharedShardCopy.Result("RETIRED", 0, 0);
            }
            case ACTIVATE -> {
                checkPair(true, verifyDirectory);
                yield new SharedShardCopy.Result("CAPTURING", 0, 0);
            }
        };
    }

    void requireActivated() throws SQLException {
        verifyWriter(false, () -> {
        });
    }

    private void verifyWriter(boolean retire, Runnable verifyDirectory) throws SQLException {
        try (var to = standby.open(); var from = active.open()) {
            to.setAutoCommit(false);
            try {
                if (!"FROZEN".equals(standby.pin(to))) {
                    throw conflict("standby is not frozen");
                }
                if (retire) {
                    active.retire(from, verifyDirectory);
                } else {
                    from.setAutoCommit(false);
                    if (!"CAPTURING".equals(active.pin(from))) {
                        throw conflict("shared primary has not been activated");
                    }
                    imported.requireBaseline(imported == active ? from : to);
                }
            } finally {
                if (!from.getAutoCommit()) {
                    from.rollback();
                }
                to.rollback();
            }
        }
    }

    VirtualShardMigrationEvidence collect() throws SQLException {
        if (migration.state() != ShardMigrationState.CUTOVER_PENDING
                && migration.state() != ShardMigrationState.ROLLBACK_PENDING) {
            throw conflict("evidence requires a pending handoff");
        }
        return checkPair(false, () -> {
        });
    }

    private VirtualShardMigrationEvidence checkPair(boolean activate, Runnable verifyDirectory) throws SQLException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (var to = standby.open(); var from = active.open()) {
            verifyDirectory.run();
            to.setAutoCommit(false);
            from.setAutoCommit(false);
            try {
                String state = active.pin(from);
                if (!"FROZEN".equals(standby.pin(to))) {
                    throw conflict("standby is not frozen");
                }
                imported.requireBaseline(imported == active ? from : to);
                if (activate && "CAPTURING".equals(state)) {
                    verifyDirectory.run();
                    return null;
                }
                if (!"FROZEN".equals(state)) {
                    throw conflict("both endpoints must be frozen");
                }
                requireDrained(from);
                requireDrained(to);
                active.requireOutboxDrained(from);
                standby.requireOutboxDrained(to);
                SharedShardCopy.requireSameStructure(from, active, to, standby);
                var origin = MySqlShardDigest.slice(from, migration, layout, active.transfer(), maxRows, segmentRows,
                        deadline);
                var replica = MySqlShardDigest.slice(to, migration, layout, standby.transfer(), maxRows, segmentRows,
                        deadline);
                if (!origin.routedTables().equals(replica.routedTables())) {
                    throw conflict("shared shard counts or checksums differ");
                }
                requireTime(deadline);
                if (activate) {
                    active.activate(from);
                    verifyDirectory.run();
                    requireTime(deadline);
                    from.commit();
                    return null;
                }
                return evidence(origin);
            } finally {
                from.rollback();
                to.rollback();
            }
        }
    }

    private void requireDrained(Connection db) throws SQLException {
        try (var query = db.prepareStatement("""
                SELECT 1 FROM emall_shard_delta WHERE migration_id=?
                AND (revision<>applied_revision OR revision<=0 OR owner_id<=0) LIMIT 1
                """)) {
            query.setString(1, migration.migrationId());
            try (var rows = query.executeQuery()) {
                if (rows.next()) {
                    throw conflict("shared shard has unacknowledged or invalid changes");
                }
            }
        }
    }

    private VirtualShardMigrationEvidence evidence(ShardSliceAudit.Snapshot snapshot) {
        var digest = MySqlShardSwitchVerifier.sha256();
        long count = 0;
        for (var entry : new TreeMap<>(snapshot.routedTables()).entrySet()) {
            var table = entry.getValue();
            count += table.rows();
            String line = entry.getKey() + ":" + table.rows() + ":" + table.checksum() + "\n";
            digest.update(line.getBytes(StandardCharsets.UTF_8));
        }
        String checksum = HexFormat.of().formatHex(digest.digest());
        String cursor = "shared:" + migration.migrationId() + ":" + migration.epoch() + ":" + primary.serverUuid() + ":"
                + other.serverUuid() + ":" + layout.fingerprint();
        var fence = new VirtualShardMigrationEvidence.Fence(migration.migrationId(), migration.mappingVersion(),
                Instant.now(), true);
        return new VirtualShardMigrationEvidence(cursor, count, count, checksum, checksum, 0L, fence);
    }
}
