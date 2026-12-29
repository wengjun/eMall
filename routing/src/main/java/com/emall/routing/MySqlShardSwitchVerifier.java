package com.emall.routing;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.stereotype.Component;

@Component
class MySqlShardSwitchVerifier {
    private final List<Endpoint> endpoints;
    private final java.util.UUID sharedMigrationId;
    private final int maxRows;
    private final int segmentRows;
    private final Semaphore slot = new Semaphore(1);

    MySqlShardSwitchVerifier(ShardSwitchCheckProperties properties) {
        endpoints = properties.approved();
        sharedMigrationId = properties.getSharedMigrationId();
        maxRows = properties.getMaxRows();
        segmentRows = properties.getSegmentRows();
    }

    VirtualShardMigrationEvidence collect(VirtualShardPlacement frozen, ShardBaseLayout layout,
            List<VirtualShardPlacement> overrides) {
        if (sharedMigrationId != null) {
            var shared = handoff(frozen, layout);
            if (!overrides.contains(frozen)) {
                throw conflict("shared migration is not the current witnessed placement");
            }
            if (!slot.tryAcquire()) {
                throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "another shard verification is running");
            }
            try {
                return shared.collect();
            } catch (SQLException cause) {
                var failure = new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "cannot verify shared handoff");
                failure.initCause(cause);
                throw failure;
            } finally {
                slot.release();
            }
        }
        var source = approved(frozen, frozen.primary());
        var target = approved(frozen, frozen.migrationTarget());
        if (source == target || !source.schema().equals(target.schema())
                || !source.placement().physicalTables().equals(target.placement().physicalTables())) {
            throw conflict("dedicated replication requires identical schemas and tables on distinct servers");
        }
        requireExclusivePlacement(frozen, layout, overrides);
        if (!slot.tryAcquire()) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "another shard verification is running");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (var primary = source.connect(); var replica = target.connect()) {
            var executed = check(primary, source, null);
            var applied = check(replica, target, source);
            requireSameTransactions(primary, executed, applied);
            var tables = source.placement().physicalTables();
            var verified = MySqlShardDigest.compare(primary, replica, tables, maxRows, segmentRows, deadline);
            if (!executed.equals(check(primary, source, null)) || !applied.equals(check(replica, target, source))) {
                throw conflict("replication position changed during verification");
            }
            requireTime(deadline);
            var fence = new VirtualShardMigrationEvidence.Fence(frozen.migrationId(), frozen.mappingVersion(),
                    Instant.now(), true);
            return new VirtualShardMigrationEvidence(cursor(source, target, executed), verified.rows(), verified.rows(),
                    verified.checksum(), verified.checksum(), 0L, fence);
        } catch (SQLException cause) {
            var failure =
                    new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "cannot verify the frozen MySQL pair");
            failure.initCause(cause);
            throw failure;
        } finally {
            slot.release();
        }
    }

    SharedShardCopy copy(VirtualShardPlacement migration, ShardBaseLayout layout) {
        var source = approved(migration, migration.primary());
        return new SharedShardCopy(migration, layout, source, counterpart(migration, source), maxRows, segmentRows);
    }

    SharedShardHandoff handoff(VirtualShardPlacement migration, ShardBaseLayout layout) {
        if (sharedMigrationId == null || !sharedMigrationId.toString().equals(migration.migrationId())) {
            throw conflict("shared handoff requires approval for this migration");
        }
        var primary = approved(migration, migration.primary());
        return new SharedShardHandoff(migration, layout, primary, counterpart(migration, primary), maxRows,
                segmentRows);
    }

    private Endpoint counterpart(VirtualShardPlacement migration, Endpoint source) {
        Endpoint destination;
        if (migration.migrationTarget() == null) {
            // Pre-cutover rollback removes the target from the directory. Never guess
            // between candidates.
            var candidates = endpoints.stream().filter(e -> e != source && e.namespace().equals(migration.namespace())
                    && e.virtualShard() == migration.virtualShard()).toList();
            if (candidates.size() != 1) {
                throw conflict("expected one approved rollback destination");
            }
            destination = candidates.get(0);
        } else {
            destination = approved(migration, migration.migrationTarget());
        }
        if (source == destination) {
            throw conflict("a copy requires two different servers");
        }
        return destination;
    }

    SharedShardFence sourceFence(VirtualShardPlacement migration, ShardBaseLayout layout) {
        var source = approved(migration, migration.primary());
        if (migration.migrationTarget() != null) {
            var destination = approved(migration, migration.migrationTarget());
            if (source == destination
                    || !destination.placement().physicalTables().keySet().equals(layout.tables().keySet())) {
                throw conflict("source fence requires a distinct approved destination with the complete table set");
            }
        }
        return new SharedShardFence(source, migration, layout);
    }

    ShardSliceAudit audit(VirtualShardPlacement migration, ShardBaseLayout layout) {
        var source = approved(migration, migration.primary());
        var destination = approved(migration, migration.migrationTarget());
        if (source == destination || !source.placement().physicalTables().keySet().equals(layout.tables().keySet())
                || !destination.placement().physicalTables().keySet().equals(layout.tables().keySet())) {
            throw conflict("slice audit requires distinct endpoints with the full routed table set");
        }
        if (!slot.tryAcquire()) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "another shard verification is running");
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try {
            var left = snapshot(source, migration, layout, deadline);
            var right = snapshot(destination, migration, layout, deadline);
            requireTime(deadline);
            return new ShardSliceAudit(migration.migrationId(), migration.mappingVersion(), migration.virtualShard(),
                    layout.fingerprint(), left, right);
        } catch (SQLException cause) {
            var failure = new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "cannot audit shared MySQL rows");
            failure.initCause(cause);
            throw failure;
        } finally {
            slot.release();
        }
    }

    private ShardSliceAudit.Snapshot snapshot(Endpoint endpoint, VirtualShardPlacement migration,
            ShardBaseLayout layout, long deadline) throws SQLException {
        requireTime(deadline);
        try (var db = endpoint.connect()) {
            db.setReadOnly(true);
            db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            db.setAutoCommit(false);
            try (var sql = db.createStatement(); var row = sql.executeQuery("SELECT @@GLOBAL.server_uuid,DATABASE()")) {
                if (!row.next() || !endpoint.serverUuid().toString().equals(row.getString(1))
                        || !endpoint.schema().equals(row.getString(2))) {
                    throw conflict("audit endpoint identity differs from approval");
                }
            }
            var snapshot = MySqlShardDigest.slice(db, migration, layout,
                    ShardTransferTables.include(migration.namespace(), endpoint.placement()), maxRows, segmentRows,
                    deadline);
            db.rollback();
            return snapshot;
        }
    }

    private Endpoint approved(VirtualShardPlacement frozen, PhysicalShardPlacement placement) {
        return endpoints.stream()
                .filter(e -> e.namespace().equals(frozen.namespace()) && e.virtualShard() == frozen.virtualShard()
                        && e.placement().equals(placement))
                .findFirst().orElseThrow(() -> conflict("no approved database for the frozen shard placement"));
    }

    static void requireExclusivePlacement(VirtualShardPlacement frozen, ShardBaseLayout layout,
            List<VirtualShardPlacement> overrides) {
        var byShard = new HashMap<Integer, VirtualShardPlacement>();
        overrides.forEach(p -> byShard.put(p.virtualShard(), p));
        if (!frozen.equals(byShard.get(frozen.virtualShard()))) {
            throw conflict("frozen mapping changed before verification");
        }
        var pair = Set.of(frozen.primary().databaseName(), frozen.migrationTarget().databaseName());
        for (int i = 0; i < layout.virtualShardCount(); i++) {
            if (i == frozen.virtualShard()) {
                continue;
            }
            var placement = byShard.get(i);
            var primary = placement == null ? layout.placement(i) : placement.primary();
            if (pair.contains(primary.databaseName()) || placement != null && placement.migrationTarget() != null
                    && pair.contains(placement.migrationTarget().databaseName())) {
                throw conflict("whole-server verification cannot switch a shared shard database");
            }
        }
    }

    private String check(Connection connection, Endpoint server, Endpoint upstream) throws SQLException {
        String executed;
        try (var query = connection.createStatement(); var row = query.executeQuery("""
                SELECT @@GLOBAL.server_uuid, DATABASE(), @@GLOBAL.gtid_executed, @@GLOBAL.super_read_only,
                       @@GLOBAL.gtid_mode, @@GLOBAL.log_bin, @@GLOBAL.gtid_owned, @@GLOBAL.performance_schema
                """)) {
            if (!row.next() || !server.serverUuid().toString().equals(row.getString(1))
                    || !server.schema().equals(row.getString(2)) || !row.getBoolean(4) || !"ON".equals(row.getString(5))
                    || !row.getBoolean(6) || !row.getString(7).isBlank() || !row.getBoolean(8)) {
                throw conflict("database identity, write fence or GTID configuration is invalid");
            }
            executed = row.getString(3);
            if (executed == null || executed.isBlank()) {
                throw conflict("source history must not be empty");
            }
        }
        requireDrained(connection);
        try (var query = connection.createStatement(); var row = query.executeQuery("SHOW REPLICA STATUS")) {
            if (upstream == null) {
                if (row.next()) {
                    throw conflict("the primary must not have a replication channel");
                }
            } else if (!row.next() || !upstream.serverUuid().toString().equals(row.getString("Source_UUID"))
                    || !"No".equals(row.getString("Replica_IO_Running"))
                    || !"No".equals(row.getString("Replica_SQL_Running")) || row.getInt("Last_IO_Errno") != 0
                    || row.getInt("Last_SQL_Errno") != 0 || row.getInt("Auto_Position") != 1
                    || !row.getString("Channel_Name").isEmpty() || row.next()) {
                throw conflict("replica must have a single stopped, error-free GTID channel from the approved primary");
            }
        }
        return executed;
    }

    static void requireDrained(Connection connection) throws SQLException {
        try (var query = connection.createStatement(); var locks = query.executeQuery("""
                SELECT 1 FROM performance_schema.data_locks
                 WHERE OBJECT_SCHEMA=DATABASE() AND LOCK_TYPE='TABLE' AND LOCK_MODE NOT IN ('IS','S')
                 LIMIT 1
                """)) {
            if (locks.next()) {
                throw conflict("business database still has in-flight writers");
            }
        }
    }

    private void requireSameTransactions(Connection connection, String executed, String applied) throws SQLException {
        try (var query =
                connection.prepareStatement("SELECT GTID_SUBSET(?, @@GLOBAL.gtid_executed), GTID_SUBSET(?, ?)")) {
            query.setString(1, applied);
            query.setString(2, executed);
            query.setString(3, applied);
            try (var row = query.executeQuery()) {
                if (!row.next() || !row.getBoolean(1) || !row.getBoolean(2)) {
                    throw conflict("replica is missing source transactions or has divergent GTIDs");
                }
            }
        }
    }

    private String cursor(Endpoint source, Endpoint target, String executed) {
        byte[] digest = sha256().digest(executed.getBytes(StandardCharsets.UTF_8));
        return "gtid-sha256:" + source.serverUuid() + ":" + target.serverUuid() + ":"
                + HexFormat.of().formatHex(digest);
    }

    static MessageDigest sha256() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException("SHA-256 is unavailable", failure);
        }
    }

    static void requireTime(long deadline) {
        if (System.nanoTime() - deadline >= 0) {
            throw conflict("verification exceeded the permitted scan time");
        }
    }

    static BusinessException conflict(String message) {
        return new BusinessException(ErrorCode.CONFLICT, message);
    }
}
