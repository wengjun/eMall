package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;
import static com.emall.routing.MySqlShardSwitchVerifier.requireTime;

import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.MySqlShardDigest.Scan;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

// A source snapshot and the target commit are independent. Only acknowledge a revision after the target commits.
final class SharedShardCopy {
    enum Action {
        PREPARE,
        BASELINE,
        REPLAY,
        DISCARD;

        boolean allowed(ShardMigrationState phase) {
            return switch (this) {
                case PREPARE -> phase == ShardMigrationState.PREPARING;
                case BASELINE -> phase == ShardMigrationState.COPYING;
                case REPLAY -> phase == ShardMigrationState.CATCHING_UP || phase == ShardMigrationState.VERIFYING
                        || phase == ShardMigrationState.CUTOVER_PENDING;
                case DISCARD -> phase == ShardMigrationState.ROLLED_BACK;
            };
        }
    }

    record Result(String status, int owners, int rows) {
    }

    private final VirtualShardPlacement migration;
    private final ShardBaseLayout layout;
    private final Endpoint destination;
    private final SharedShardFence source;
    private final SharedShardFence target;
    private final int maxRows;
    private final int segmentRows;

    SharedShardCopy(VirtualShardPlacement migration, ShardBaseLayout layout, Endpoint primary, Endpoint destination,
            int maxRows, int segmentRows) {
        this(migration, layout, destination, new SharedShardFence(primary, migration, layout),
                SharedShardFence.destination(destination, migration, layout), maxRows, segmentRows);
    }

    SharedShardCopy(VirtualShardPlacement migration, ShardBaseLayout layout, Endpoint destination,
            SharedShardFence source, SharedShardFence target, int maxRows, int segmentRows) {
        this.migration = migration;
        this.layout = layout;
        this.destination = destination;
        this.maxRows = maxRows;
        this.segmentRows = segmentRows;
        this.source = source;
        this.target = target;
    }

    Result run(Action action, Runnable verifyDirectory) throws SQLException {
        if (!action.allowed(migration.state())) {
            throw conflict("copy operation not allowed in this migration phase");
        }
        return execute(action, verifyDirectory);
    }

    Result reverse(Runnable verifyDirectory) throws SQLException {
        if (migration.state() != ShardMigrationState.OBSERVING
                && migration.state() != ShardMigrationState.ROLLBACK_PENDING) {
            throw conflict("reverse replay requires a switched primary");
        }
        return execute(Action.REPLAY, verifyDirectory);
    }

    private Result execute(Action action, Runnable verifyDirectory) throws SQLException {
        if (action == Action.PREPARE) {
            if (!"CAPTURING".equals(source.run(SharedShardFence.Action.CHECK, verifyDirectory))) {
                throw conflict("enable change capture before preparing the target");
            }
            return new Result(target.run(SharedShardFence.Action.INSTALL, verifyDirectory), 0, 0);
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        try (var to = target.open()) {
            verifyDirectory.run();
            transaction(to);
            try {
                boolean ready = target.beginImport(to);
                if (action == Action.DISCARD) {
                    return discard(to, ready, verifyDirectory, deadline);
                }
                if (action == Action.BASELINE && ready) {
                    to.rollback();
                    return new Result("BASELINE_ALREADY_COMMITTED", 0, 0);
                }
                if (action == Action.REPLAY && !ready) {
                    throw conflict("a committed baseline is required before replay");
                }
                try (var from = source.open()) {
                    transaction(from);
                    try {
                        return transfer(from, to, action, verifyDirectory, deadline);
                    } catch (RuntimeException | SQLException failure) {
                        from.rollback();
                        throw failure;
                    }
                }
            } catch (RuntimeException | SQLException failure) {
                if (!to.getAutoCommit()) {
                    to.rollback();
                }
                throw failure;
            }
        }
    }

    private void transaction(Connection db) throws SQLException {
        db.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
        db.setAutoCommit(false);
    }

    private Result transfer(Connection from, Connection to, Action action, Runnable verifyDirectory, long deadline)
            throws SQLException {
        String expected = switch (migration.state()) {
            case CUTOVER_PENDING, ROLLBACK_PENDING -> "FROZEN";
            default -> "CAPTURING";
        };
        if (!source.pin(from).equals(expected)) {
            throw conflict("source isolation does not match migration phase");
        }
        if (migration.state() == ShardMigrationState.OBSERVING
                || migration.state() == ShardMigrationState.ROLLBACK_PENDING) {
            source.requireBaseline(from);
        }
        requireSameStructure(from, source, to, target);
        boolean replay = action == Action.REPLAY;
        var revisions = replay ? pending(from) : Map.<Long, Long>of();
        if (replay && revisions.isEmpty()) {
            to.rollback();
            from.rollback();
            return new Result("NO_PENDING_KEYS_IN_SNAPSHOT", 0, 0);
        }
        Set<Long> selected = replay ? revisions.keySet() : null;
        if (replay) {
            clear(to, selected, deadline);
        } else if (rows(targetSlice(to, null, deadline, null)) != 0) {
            throw conflict("baseline requires an empty destination slice");
        }
        ShardSliceAudit.Snapshot copied;
        try (var writer = new Inserts(to, destination)) {
            copied = MySqlShardDigest.slice(from, migration, layout, source.transfer(), maxRows, segmentRows, deadline,
                    selected, writer);
        }
        if (!copied.routedTables().equals(targetSlice(to, selected, deadline, null).routedTables())) {
            throw conflict("target rows differ from the source snapshot");
        }
        target.endImport(to, true);
        verifyDirectory.run();
        requireTime(deadline);
        to.commit();
        // A crash here leaves the same owners pending. Replacing the complete owner
        // also propagates deletes.
        verifyDirectory.run();
        if (replay) {
            acknowledge(from, revisions, deadline);
        }
        from.commit();
        return new Result(replay ? "REPLAYED" : "BASELINE_COMMITTED", revisions.size(), rows(copied));
    }

    static void requireSameStructure(Connection from, SharedShardFence source, Connection to, SharedShardFence target)
            throws SQLException {
        for (String table : source.transfer().physicalTables().keySet()) {
            var origin = source.transfer().resolveTableName(table);
            var replica = target.transfer().resolveTableName(table);
            if (!MySqlShardDigest.structure(from, origin).equals(MySqlShardDigest.structure(to, replica))) {
                throw conflict("source and target table definitions differ");
            }
        }
    }

    private Map<Long, Long> pending(Connection from) throws SQLException {
        var batch = new LinkedHashMap<Long, Long>();
        try (var query = from.prepareStatement("""
                SELECT owner_id,revision FROM emall_shard_delta WHERE migration_id=? AND applied_revision<revision
                ORDER BY applied_revision,owner_id LIMIT ?
                """)) {
            query.setString(1, migration.migrationId());
            query.setInt(2, segmentRows);
            try (var row = query.executeQuery()) {
                while (row.next()) {
                    long owner = row.getLong(1);
                    long revision = row.getLong(2);
                    if (owner <= 0 || layout.virtualShard(owner) != migration.virtualShard() || revision <= 0) {
                        throw conflict("invalid owner or revision in the change queue");
                    }
                    batch.put(owner, revision);
                }
            }
        }
        return batch;
    }

    private void acknowledge(Connection from, Map<Long, Long> batch, long deadline) throws SQLException {
        try (var update = from.prepareStatement("""
                UPDATE emall_shard_delta SET applied_revision=?
                WHERE migration_id=? AND owner_id=? AND revision>=? AND applied_revision<?
                """)) {
            for (var entry : batch.entrySet()) {
                requireTime(deadline);
                long revision = entry.getValue();
                update.setLong(1, revision);
                update.setString(2, migration.migrationId());
                update.setLong(3, entry.getKey());
                update.setLong(4, revision);
                update.setLong(5, revision);
                if (update.executeUpdate() != 1) {
                    throw conflict("cannot acknowledge the copied owner revision");
                }
            }
        }
    }

    private Result discard(Connection to, boolean ready, Runnable verifyDirectory, long deadline) throws SQLException {
        // Never delete rows that were present before a failed baseline attempt.
        int removed = ready ? clear(to, null, deadline) : 0;
        if (ready && rows(targetSlice(to, null, deadline, null)) != 0) {
            throw conflict("discard left imported rows behind");
        }
        target.endImport(to, false);
        verifyDirectory.run();
        requireTime(deadline);
        to.commit();
        to.setAutoCommit(true);
        verifyDirectory.run();
        try (var sql = to.createStatement()) {
            target.remove(sql);
        }
        return new Result("DISCARDED", 0, removed);
    }

    private ShardSliceAudit.Snapshot targetSlice(Connection to, Set<Long> owners, long deadline,
            MySqlShardDigest.RowVisitor visitor) throws SQLException {
        return MySqlShardDigest.slice(to, migration, layout, target.transfer(), maxRows, segmentRows, deadline, owners,
                visitor);
    }

    private int rows(ShardSliceAudit.Snapshot snapshot) {
        return snapshot.routedTables().values().stream().mapToInt(ShardSliceAudit.Table::rows).sum();
    }

    private int clear(Connection to, Set<Long> owners, long deadline) throws SQLException {
        // Delete children first, by their exact primary keys, never by a legacy
        // shard_id or an upsert conflict.
        var keys = new LinkedHashMap<Scan, ArrayDeque<Object[]>>();
        var prior = targetSlice(to, owners, deadline, (logical, scan, row) -> {
            Object[] key = new Object[scan.keyIndexes().size()];
            for (int i = 0; i < key.length; i++) {
                key[i] = row.getObject(scan.keyIndexes().get(i));
            }
            keys.computeIfAbsent(scan, ignored -> new ArrayDeque<>()).add(key);
        });
        var order = new ArrayDeque<>(keys.keySet());
        while (!order.isEmpty()) {
            var scan = order.removeLast();
            String predicate = scan.keyIndexes().stream().map(i -> scan.columns().get(i - 1) + "=?")
                    .collect(Collectors.joining(" AND "));
            try (var delete = to.prepareStatement("DELETE FROM " + scan.table() + " WHERE " + predicate)) {
                for (Object[] key : keys.get(scan)) {
                    requireTime(deadline);
                    for (int i = 0; i < key.length; i++) {
                        delete.setObject(i + 1, key[i]);
                    }
                    if (delete.executeUpdate() != 1) {
                        throw conflict("target key changed during replay");
                    }
                }
            }
        }
        return rows(prior);
    }

    private static final class Inserts implements MySqlShardDigest.RowVisitor, AutoCloseable {
        private final Connection connection;
        private final Endpoint destination;
        private PreparedStatement insert;
        private String last;

        private Inserts(Connection connection, Endpoint destination) {
            this.connection = connection;
            this.destination = destination;
        }

        @Override
        public void accept(String logical, Scan scan, ResultSet row) throws SQLException {
            int fields = scan.columns().size();
            if (!logical.equals(last)) {
                close();
                String table = MySqlShardDigest.quote(destination.placement().resolveTableName(logical));
                insert = connection.prepareStatement("INSERT INTO " + table + " (" + String.join(",", scan.columns())
                        + ") VALUES (" + String.join(",", Collections.nCopies(fields, "?")) + ")");
                last = logical;
            }
            for (int i = 1; i <= fields; i++) {
                insert.setObject(i, row.getObject(i));
            }
            if (insert.executeUpdate() != 1) {
                throw conflict("failed to import a routed row");
            }
        }

        @Override
        public void close() throws SQLException {
            if (insert != null) {
                insert.close();
            }
        }
    }
}
