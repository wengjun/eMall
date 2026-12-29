package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardFenceTriggers.Trigger;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Operator process only. The web service never installs triggers or opens a privileged connection.
final class SharedShardFence {
    enum Action {
        INSTALL,
        CHECK,
        FREEZE,
        REMOVE
    }

    private final Endpoint source;
    private final PhysicalShardPlacement transfer;
    private final ShardBaseLayout layout;
    private final String outstandingClaims;
    private final boolean target;
    private final String binding;
    private final String migrationId;
    private final String assignments;
    private final List<Trigger> triggers;

    SharedShardFence(Endpoint source, VirtualShardPlacement placement, ShardBaseLayout layout) {
        this(source, placement, layout, false);
    }

    static SharedShardFence destination(Endpoint endpoint, VirtualShardPlacement migration, ShardBaseLayout layout) {
        var local = new VirtualShardPlacement(migration.namespace(), migration.virtualShard(),
                migration.mappingVersion(), migration.epoch(), migration.state(), endpoint.placement(),
                migration.primary(), migration.cutoverNotBefore(), migration.updatedAt(), migration.migrationId());
        return new SharedShardFence(endpoint, local, layout, true);
    }

    private SharedShardFence(Endpoint source, VirtualShardPlacement placement, ShardBaseLayout layout, boolean target) {
        this.source = source;
        this.layout = layout;
        this.target = target;
        var tables = switch (placement.namespace()) {
            case "inventory" -> Set.of("inventory_item", "inventory_bucket", "inventory_reservation");
            case "order" -> Set.of("order_record", "order_payment_confirmation", "order_create_saga", "outbox_event");
            case "payment" -> Set.of("payment_order", "payment_ledger_entry", "payment_channel_statement",
                    "payment_reconciliation_record");
            case "product" -> Set.of("product", "outbox_event");
            default -> throw conflict("unsupported migration namespace");
        };
        if (!placement.namespace().equals(source.namespace()) || placement.virtualShard() != source.virtualShard()
                || placement.virtualShard() >= layout.virtualShardCount()
                || !placement.primary().equals(source.placement()) || !layout.tables().keySet().equals(tables)
                || !source.placement().physicalTables().keySet().equals(tables) || placement.migrationId() == null
                || !placement.migrationId().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")) {
            throw conflict("expected a complete approved source and migration identity");
        }
        var identity = List.of("mapping_namespace='" + placement.namespace() + "'",
                "virtual_shard=" + placement.virtualShard(), "migration_id='" + placement.migrationId() + "'",
                "epoch=" + placement.epoch(), "layout_sha256='" + layout.fingerprint() + "'",
                "server_uuid='" + source.serverUuid() + "'");
        binding = String.join(" AND ", identity);
        migrationId = placement.migrationId();
        assignments = String.join(",", identity);
        transfer = ShardTransferTables.include(placement.namespace(), source.placement());
        triggers = ShardFenceTriggers.build(placement, transfer, layout, binding, target);
        String owner = ShardSliceAudit.ownerExpression(placement, transfer, "outbox_event");
        outstandingClaims = "SELECT " + owner + " FROM `" + transfer.resolveTableName("outbox_event")
                + "` WHERE status='PROCESSING' AND (claimed_until IS NULL OR claimed_until>CURRENT_TIMESTAMP(6))";
    }

    PhysicalShardPlacement transfer() {
        return transfer;
    }

    Connection open() throws SQLException {
        var db = source.connect();
        try (var sql = db.createStatement()) {
            sql.setQueryTimeout(15);
            sql.execute("SET SESSION lock_wait_timeout=5, SESSION innodb_lock_wait_timeout=5");
            try (var row = sql.executeQuery("SELECT @@GLOBAL.server_uuid,DATABASE(),@@GLOBAL.read_only")) {
                if (!row.next() || !source.serverUuid().toString().equals(row.getString(1))
                        || !source.schema().equals(row.getString(2)) || row.getBoolean(3)) {
                    throw conflict("fence endpoint is not the approved writable source");
                }
            }
            // Session lock survives DDL commits and is released when this dedicated
            // connection closes.
            if (!one(sql, "SELECT GET_LOCK('emall-shard-fence-maintenance',0)")) {
                throw conflict("another shard fence operation is in progress");
            }
            return db;
        } catch (RuntimeException | SQLException failure) {
            db.close();
            throw failure;
        }
    }

    String run(Action action, Runnable verifyDirectory) throws SQLException {
        if (target && action != Action.INSTALL && action != Action.CHECK) {
            throw conflict("target fence requires explicit import cleanup");
        }
        try (var db = open(); var sql = db.createStatement()) {
            sql.setQueryTimeout(15);
            verifyDirectory.run();
            if (action == Action.INSTALL) {
                install(sql);
            } else if (action == Action.REMOVE) {
                remove(sql);
                verifyDirectory.run();
                return "REMOVED";
            }
            if (action == Action.FREEZE) {
                db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            }
            db.setAutoCommit(false);
            try {
                String result = inspect(sql, action);
                verifyDirectory.run();
                db.commit();
                return result;
            } catch (RuntimeException | SQLException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    private void install(Statement sql) throws SQLException {
        for (String table : transfer.physicalTables().values()) {
            requireTransactional(sql, table);
        }
        sql.execute("""
                CREATE TABLE IF NOT EXISTS emall_shard_fence (
                    mapping_namespace VARCHAR(64) NOT NULL, virtual_shard INT NOT NULL,
                    migration_id CHAR(36) NOT NULL UNIQUE, epoch BIGINT NOT NULL, layout_sha256 CHAR(64) NOT NULL,
                    server_uuid CHAR(36) NOT NULL, state ENUM('CAPTURING','FROZEN') NOT NULL,
                    baseline_ready BOOLEAN NOT NULL DEFAULT FALSE,
                    PRIMARY KEY(mapping_namespace,virtual_shard)
                ) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin
                """);
        sql.execute("""
                CREATE TABLE IF NOT EXISTS emall_shard_delta (
                    migration_id CHAR(36) NOT NULL, owner_id BIGINT NOT NULL, revision BIGINT NOT NULL,
                    applied_revision BIGINT NOT NULL DEFAULT 0, PRIMARY KEY(migration_id,owner_id)
                ) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin
                """);
        sql.execute("""
                CREATE TABLE IF NOT EXISTS emall_shard_import (
                    writer_connection BIGINT UNSIGNED PRIMARY KEY, migration_id CHAR(36) NOT NULL
                ) ENGINE=InnoDB DEFAULT CHARSET=ascii COLLATE=ascii_bin
                """);
        requireControlTables(sql);
        String initial = target ? "FROZEN" : "CAPTURING";
        if (!one(sql, "SELECT COUNT(*) FROM emall_shard_fence WHERE " + binding + " AND state='" + initial + "'")) {
            sql.executeUpdate("INSERT INTO emall_shard_fence SET " + assignments + ", state='" + initial + "'");
        }
        // Resume a partial install only when every existing trigger matches exactly.
        for (var trigger : triggers) {
            if (!installed(sql, trigger)) {
                sql.execute(trigger.create());
            }
        }
    }

    private String inspect(Statement sql, Action action) throws SQLException {
        // Pin the table definitions until the freeze commits, including for a migration
        // with no traffic.
        for (String table : transfer.physicalTables().values()) {
            requireTransactional(sql, table);
        }
        requireControlTables(sql);
        for (var trigger : triggers) {
            if (!installed(sql, trigger)) {
                throw conflict("incomplete shard fence trigger set");
            }
        }
        if (action == Action.FREEZE) {
            // The exclusive lock waits for every transaction that took the shared lock in
            // its trigger.
            sql.executeUpdate(
                    "UPDATE emall_shard_fence SET state='FROZEN' WHERE " + binding + " AND state='CAPTURING'");
            requireOutboxDrained(sql.getConnection());
        }
        try (var row = sql.executeQuery("SELECT state FROM emall_shard_fence WHERE " + binding + " FOR SHARE")) {
            if (!row.next() || action == Action.FREEZE && !"FROZEN".equals(row.getString(1))
                    || target && action == Action.INSTALL && !"FROZEN".equals(row.getString(1))
                    || !target && action == Action.INSTALL && !"CAPTURING".equals(row.getString(1))) {
                throw conflict("missing or inconsistent shard fence");
            }
            return row.getString(1);
        }
    }

    void requireOutboxDrained(Connection db) throws SQLException {
        // Read after the fence lock wait. A publisher may have committed a claim while
        // we waited.
        try (var query = db.prepareStatement(outstandingClaims)) {
            query.setQueryTimeout(10);
            query.setFetchSize(Integer.MIN_VALUE);
            try (var claims = query.executeQuery()) {
                while (claims.next()) {
                    if (ShardSliceAudit.belongs(layout, source.virtualShard(), claims.getString(1))) {
                        throw conflict("outbox delivery is still in flight or missing its lease deadline");
                    }
                }
            }
        }
    }

    String pin(Connection db) throws SQLException {
        if (db.getAutoCommit()) {
            throw conflict("pinning a shard fence requires a transaction");
        }
        try (var sql = db.createStatement()) {
            return inspect(sql, Action.CHECK);
        }
    }

    void requireBaseline(Connection db) throws SQLException {
        try (var sql = db.createStatement()) {
            if (!target || !one(sql, "SELECT baseline_ready FROM emall_shard_fence WHERE " + binding + " FOR SHARE")) {
                throw conflict("missing committed shared baseline");
            }
        }
    }

    String freezeDestination(Runnable verifyDirectory) throws SQLException {
        if (!target) {
            throw conflict("expected the original destination");
        }
        try (var db = open(); var sql = db.createStatement()) {
            verifyDirectory.run();
            db.setTransactionIsolation(Connection.TRANSACTION_READ_COMMITTED);
            db.setAutoCommit(false);
            try {
                requireBaseline(db);
                String state = inspect(sql, Action.FREEZE);
                verifyDirectory.run();
                db.commit();
                return state;
            } catch (SQLException | RuntimeException failure) {
                db.rollback();
                throw failure;
            }
        }
    }

    void activate(Connection db) throws SQLException {
        if (db.getAutoCommit()) {
            throw conflict("activation requires a pinned transaction");
        }
        try (var sql = db.createStatement()) {
            if (sql.executeUpdate(
                    "UPDATE emall_shard_fence SET state='CAPTURING' WHERE " + binding + " AND state='FROZEN'") != 1) {
                throw conflict("cannot activate shared shard");
            }
        }
    }

    boolean beginImport(Connection db) throws SQLException {
        if (!"FROZEN".equals(pin(db))) {
            throw conflict("missing target write isolation");
        }
        // Keep the fence shared while changing rows. A stale writer may hold a business
        // row before its trigger.
        try (var sql = db.createStatement()) {
            if (sql.executeUpdate("INSERT INTO emall_shard_import(writer_connection,migration_id)"
                    + " VALUES(CONNECTION_ID(),'" + migrationId + "')") != 1) {
                throw conflict("cannot acquire target import permit");
            }
            // The original source already contains the baseline during reverse replay.
            return !target || one(sql, "SELECT baseline_ready FROM emall_shard_fence WHERE " + binding);
        }
    }

    void endImport(Connection db, boolean ready) throws SQLException {
        try (var sql = db.createStatement()) {
            if (db.getAutoCommit() || sql.executeUpdate("DELETE FROM emall_shard_import"
                    + " WHERE writer_connection=CONNECTION_ID() AND migration_id='" + migrationId + "'") != 1) {
                throw conflict("target import permit was lost");
            }
            if (target && sql.executeUpdate("UPDATE emall_shard_fence SET baseline_ready=" + (ready ? 1 : 0) + " WHERE "
                    + binding + " AND state='FROZEN'") != 1) {
                throw conflict("target baseline was not recorded");
            }
        }
    }

    void retire(Connection db, Runnable verifyDirectory) throws SQLException {
        try (var sql = db.createStatement()) {
            requireControlTables(sql);
            verifyDirectory.run();
            if (one(sql, "SELECT COUNT(*) FROM emall_shard_fence WHERE " + binding + " AND state='CAPTURING'")) {
                remove(sql);
                verifyDirectory.run();
                return;
            }
            // A previous process may have finished the DDL but lost the directory
            // acknowledgement.
            if (one(sql, "SELECT COUNT(*) FROM emall_shard_fence WHERE " + binding)) {
                throw conflict("cannot retire a frozen primary");
            }
            for (var trigger : triggers) {
                if (installed(sql, trigger)) {
                    throw conflict("cannot retire orphaned fence triggers");
                }
            }
        }
    }

    void remove(Statement sql) throws SQLException {
        requireControlTables(sql);
        if (!one(sql, "SELECT COUNT(*) FROM emall_shard_fence WHERE " + binding)) {
            throw conflict("cannot remove another migration's fence");
        }
        for (var trigger : triggers) {
            installed(sql, trigger);
        }
        for (var trigger : triggers) {
            sql.execute("DROP TRIGGER IF EXISTS `" + trigger.name() + "`");
        }
        if (sql.executeUpdate("DELETE FROM emall_shard_fence WHERE " + binding) != 1) {
            throw conflict("source fence changed during removal");
        }
    }

    private static boolean installed(Statement sql, Trigger trigger) throws SQLException {
        try (var row = sql.executeQuery("""
                SELECT EVENT_OBJECT_TABLE,EVENT_MANIPULATION,ACTION_TIMING,ACTION_STATEMENT
                FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE() AND TRIGGER_NAME='""" + trigger.name()
                + "'")) {
            if (!row.next()) {
                return false;
            }
            if (!trigger.table().equals(row.getString(1)) || !trigger.event().equals(row.getString(2))
                    || !"AFTER".equals(row.getString(3)) || !trigger.body().equals(row.getString(4))) {
                throw conflict("shard fence trigger differs from the expected definition");
            }
            return true;
        }
    }

    private static void requireControlTables(Statement sql) throws SQLException {
        requireTransactional(sql, "emall_shard_fence");
        requireTransactional(sql, "emall_shard_delta");
        requireTransactional(sql, "emall_shard_import");
        if (!one(sql, "SELECT NOT EXISTS(SELECT 1 FROM emall_shard_import)")) {
            throw conflict("unexpected committed import permit");
        }
        // An extra unique key could silently merge changes for different migrations or
        // owners.
        var keys = new HashSet<String>();
        try (var rows = sql.executeQuery("""
                SELECT TABLE_NAME, INDEX_NAME, GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX)
                FROM information_schema.STATISTICS WHERE TABLE_SCHEMA=DATABASE() AND NON_UNIQUE=0
                    AND TABLE_NAME IN ('emall_shard_fence','emall_shard_delta','emall_shard_import')
                GROUP BY TABLE_NAME, INDEX_NAME
                """)) {
            while (rows.next()) {
                keys.add(rows.getString(1) + "." + rows.getString(2) + ":" + rows.getString(3));
            }
        }
        if (!keys.equals(Set.of("emall_shard_fence.PRIMARY:mapping_namespace,virtual_shard",
                "emall_shard_fence.migration_id:migration_id", "emall_shard_delta.PRIMARY:migration_id,owner_id",
                "emall_shard_import.PRIMARY:writer_connection")) || !one(sql, """
                        SELECT COUNT(*)=4 FROM information_schema.COLUMNS
                        WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='emall_shard_delta' AND IS_NULLABLE='NO'
                          AND EXTRA='' AND ((COLUMN_NAME='migration_id' AND COLUMN_TYPE='char(36)')
                          OR (COLUMN_NAME IN ('owner_id','revision') AND COLUMN_TYPE='bigint')
                          OR (COLUMN_NAME='applied_revision' AND COLUMN_TYPE='bigint' AND COLUMN_DEFAULT='0'))
                        """)) {
            throw conflict("unexpected shard fence control table definition");
        }
    }

    private static void requireTransactional(Statement sql, String table) throws SQLException {
        sql.executeQuery("SELECT 1 FROM `" + table + "` LIMIT 0").close();
        if (!one(sql,
                "SELECT COUNT(*) FROM information_schema.TABLES WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='" + table
                        + "' AND ENGINE='InnoDB' AND TABLE_TYPE='BASE TABLE'")
                || !one(sql,
                        "SELECT COUNT(*)=0 FROM information_schema.REFERENTIAL_CONSTRAINTS WHERE "
                                + "CONSTRAINT_SCHEMA=DATABASE() AND TABLE_NAME='" + table + "' AND "
                                + "(UPDATE_RULE IN ('CASCADE','SET NULL') OR DELETE_RULE IN ('CASCADE','SET NULL'))")) {
            throw conflict("shard fencing requires InnoDB tables without cascading writes");
        }
    }

    private static boolean one(Statement sql, String query) throws SQLException {
        try (var row = sql.executeQuery(query)) {
            return row.next() && row.getInt(1) == 1;
        }
    }
}
