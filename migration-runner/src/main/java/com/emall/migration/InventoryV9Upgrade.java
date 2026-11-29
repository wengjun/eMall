package com.emall.migration;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

/**
 * Offline conversion of colocated physical inventory tables; normal rollout
 * jobs never opt in.
 */
final class InventoryV9Upgrade {
    private static final String PENDING = "V9_PENDING";
    private static final String BATCH = "emall_v9_opening_batch";
    private static final int BATCH_SIZE = 256;

    private InventoryV9Upgrade() {
    }

    static void run(Connection db, List<PhysicalTableRule> rules) throws SQLException {
        var item = rule(rules, "inventory_item");
        var bucket = rule(rules, "inventory_bucket");
        var holds = rule(rules, "inventory_reservation");
        if (item.tableShardCount() < 2 || item.tableShardCount() != bucket.tableShardCount()
                || item.tableShardCount() != holds.tableShardCount() || !db.getAutoCommit()) {
            throw new SQLException(
                    "offline inventory conversion requires matching physical layouts and a dedicated connection");
        }
        try (var sql = db.createStatement()) {
            // This connection-scoped lock serializes converters, not business writers.
            try (var lock = sql.executeQuery("SELECT GET_LOCK(SHA2(CONCAT(DATABASE(), ':inventory-v9'),256),0)")) {
                if (!lock.next() || lock.getInt(1) != 1) {
                    throw new SQLException("another inventory conversion owns this database");
                }
            }
            sql.execute("SET SESSION innodb_lock_wait_timeout = 10");
            checkCoverage(sql, List.of(item, bucket, holds));
            sql.execute("CREATE TEMPORARY TABLE " + BATCH + " (sku_id BIGINT PRIMARY KEY, first_bucket INT,"
                    + " carry BIGINT NOT NULL, total BIGINT NOT NULL, reserved BIGINT NOT NULL, sold BIGINT NOT NULL)"
                    + " ENGINE=InnoDB");
            var latest = PhysicalTableSchema.inspect(db, item.sourceTable());
            var old = legacyShape(latest);
            var bridge = pendingShape(latest);
            for (int i = 0; i < item.tableShardCount(); i++) {
                String name = item.tableName(i);
                var current = PhysicalTableSchema.inspect(db, name);
                if (latest.equals(current)) {
                    continue;
                }
                String bucketName = bucket.tableName(i);
                String reservationName = holds.tableName(i);
                if (current.columns().isEmpty()) {
                    for (String sibling : List.of(bucketName, reservationName)) {
                        if (!PhysicalTableSchema.inspect(db, sibling).columns().isEmpty()) {
                            reject(sql, "SELECT 1 FROM " + PhysicalTableSchema.identifier(sibling), "missing " + name);
                        }
                    }
                    continue;
                }
                if (!old.equals(current) && !bridge.equals(current)) {
                    throw new SQLException("unrecognized physical inventory schema: " + name);
                }
                if (!PhysicalTableSchema.inspect(db, "inventory_bucket")
                        .equals(PhysicalTableSchema.inspect(db, bucketName))
                        || PhysicalTableSchema.inspect(db, reservationName).columns().isEmpty()) {
                    throw new SQLException("missing or incompatible inventory companion for " + name);
                }
                requireInnoDb(db, List.of(name, bucketName, reservationName, "inventory_stock_ledger"));
                PhysicalTableSchema.inspect(db, "inventory_reservation").ensure(db, "inventory_reservation",
                        reservationName);
                String items = PhysicalTableSchema.identifier(name);
                if (old.equals(current)) {
                    sql.execute("ALTER TABLE " + items + " ADD COLUMN inventory_mode VARCHAR(32) NOT NULL DEFAULT '"
                            + PENDING
                            + "' AFTER sold, ADD COLUMN version BIGINT NOT NULL DEFAULT 0 AFTER inventory_mode,"
                            + " ADD INDEX idx_inventory_item_mode (inventory_mode,sku_id),"
                            + " ALGORITHM=INPLACE, LOCK=NONE");
                }
                var stock = new StockTables(items, PhysicalTableSchema.identifier(bucketName),
                        PhysicalTableSchema.identifier(reservationName));
                stock.verifyBalances(sql);
                while (stock.convertBatch(db, sql)) {
                    if (Thread.currentThread().isInterrupted()) {
                        throw new SQLException("inventory conversion interrupted after committed batch");
                    }
                }
                stock.verifyOpenings(sql);
                // The normal schema gate cannot pass after an implicit DDL commit or a
                // partially converted batch.
                sql.execute("ALTER TABLE " + items + " ALTER COLUMN inventory_mode SET DEFAULT 'SINGLE_ROW',"
                        + " ALGORITHM=INPLACE, LOCK=NONE");
            }
        }
    }

    private static void checkCoverage(Statement sql, List<PhysicalTableRule> rules) throws SQLException {
        var planned = new HashSet<String>();
        for (var rule : rules) {
            for (int i = 0; i < rule.tableShardCount(); i++) {
                planned.add(rule.tableName(i));
            }
        }
        String query = "SELECT table_name FROM information_schema.tables WHERE table_schema=DATABASE()"
                + " AND table_name REGEXP '^inventory_(item|bucket|reservation)_[0-9]+$'";
        try (var tables = sql.executeQuery(query)) {
            while (tables.next()) {
                String table = tables.getString(1);
                if (!planned.contains(table)) {
                    throw new SQLException("offline inventory plan excludes physical table " + table);
                }
            }
        }
    }

    private static void requireInnoDb(Connection db, List<String> tables) throws SQLException {
        try (var check = db.prepareStatement(
                "SELECT engine FROM information_schema.tables " + "WHERE table_schema=DATABASE() AND table_name=?")) {
            for (String table : tables) {
                check.setString(1, table);
                try (var rows = check.executeQuery()) {
                    if (!rows.next() || !"InnoDB".equalsIgnoreCase(rows.getString(1))) {
                        throw new SQLException("offline inventory conversion requires InnoDB: " + table);
                    }
                }
            }
        }
    }

    private static PhysicalTableRule rule(List<PhysicalTableRule> rules, String source) throws SQLException {
        return rules.stream().filter(rule -> rule.sourceTable().equals(source)).findFirst()
                .orElseThrow(() -> new SQLException("missing inventory rule: " + source));
    }

    static PhysicalTableSchema legacyShape(PhysicalTableSchema latest) throws SQLException {
        var columns = new HashMap<>(latest.columns());
        var indexes = new HashMap<>(latest.indexes());
        if (columns.remove("inventory_mode") == null || columns.remove("version") == null
                || indexes.remove("idx_inventory_item_mode") == null) {
            throw new SQLException("logical inventory schema must be migrated first");
        }
        return new PhysicalTableSchema(columns, indexes);
    }

    static PhysicalTableSchema pendingShape(PhysicalTableSchema latest) throws SQLException {
        Map<String, List<List<String>>> columns = new HashMap<>(latest.columns());
        var mode = new ArrayList<>(columns.get("inventory_mode").get(0));
        if (!"SINGLE_ROW".equals(mode.set(2, PENDING))) {
            throw new SQLException("unexpected logical inventory mode default");
        }
        columns.put("inventory_mode", List.of(mode));
        return new PhysicalTableSchema(columns, latest.indexes());
    }

    private static void reject(Statement sql, String query, String message) throws SQLException {
        try (var rows = sql.executeQuery(query + " LIMIT 1")) {
            if (rows.next()) {
                throw new SQLException(message + " (key " + rows.getString(1) + ")");
            }
        }
    }

    private record StockTables(String items, String buckets, String holds) {
        private void verifyBalances(Statement sql) throws SQLException {
            reject(sql, "SELECT b.sku_id FROM " + buckets + " b LEFT JOIN " + items
                    + " i USING(sku_id) WHERE i.sku_id IS NULL", "bucket has no inventory item");
            reject(sql,
                    "SELECT h.request_id FROM " + holds + " h LEFT JOIN " + items + " i USING(sku_id) LEFT JOIN "
                            + buckets + " b ON b.sku_id=h.sku_id AND b.bucket_no=h.bucket_no"
                            + " WHERE h.status IN ('RESERVED','CONFIRMED') AND (h.quantity<=0 OR i.sku_id IS NULL"
                            + " OR (h.bucket_no IS NOT NULL AND b.sku_id IS NULL))",
                    "reservation has no valid stock tier");
            for (boolean base : List.of(true, false)) {
                String tier = base ? "h.bucket_no IS NULL" : "h.bucket_no=t.bucket_no";
                String holdsForTier = " FROM " + holds + " h WHERE h.sku_id=t.sku_id AND " + tier;
                reject(sql,
                        "SELECT t.sku_id FROM " + (base ? items : buckets)
                                + " t WHERE t.reserved<0 OR t.sold<0 OR t.total<t.reserved+t.sold"
                                + " OR t.reserved<>(SELECT COALESCE(SUM(h.quantity),0)" + holdsForTier
                                + " AND h.status='RESERVED')" + " OR t.sold<>(SELECT COALESCE(SUM(h.quantity),0)"
                                + holdsForTier + " AND h.status='CONFIRMED')",
                        "inventory counters do not reconcile with reservation history");
            }
        }

        private boolean convertBatch(Connection db, Statement sql) throws SQLException {
            db.setAutoCommit(false);
            try {
                sql.executeUpdate("DELETE FROM " + BATCH);
                int count = sql.executeUpdate("INSERT INTO " + BATCH + """
                         (sku_id,first_bucket,carry,total,reserved,sold)
                        SELECT i.sku_id,MIN(b.bucket_no),
                          IF(COUNT(b.bucket_no)=0,0,GREATEST(i.total-i.reserved-i.sold-SUM(b.total),0)),
                          IF(COUNT(b.bucket_no)=0,i.total,GREATEST(i.total,i.reserved+i.sold+SUM(b.total))),
                          i.reserved+COALESCE(SUM(b.reserved),0),i.sold+COALESCE(SUM(b.sold),0)
                        FROM (SELECT sku_id,total,reserved,sold FROM %s WHERE inventory_mode='V9_PENDING'
                              ORDER BY sku_id LIMIT %d) i LEFT JOIN %s b USING(sku_id)
                        GROUP BY i.sku_id,i.total,i.reserved,i.sold
                        """.formatted(items, BATCH_SIZE, buckets));
                if (count > 0) {
                    reject(sql, "SELECT w.sku_id FROM " + BATCH + " w JOIN inventory_stock_ledger l USING(sku_id)",
                            "pending inventory SKU already has ledger entries");
                    sql.executeUpdate("UPDATE " + buckets + " b JOIN " + BATCH
                            + " w ON w.sku_id=b.sku_id AND w.first_bucket=b.bucket_no SET b.total=b.total+w.carry,"
                            + " b.updated_at=UTC_TIMESTAMP(6) WHERE w.carry>0");
                    sql.executeUpdate("UPDATE " + items + " i JOIN " + BATCH
                            + " w USING(sku_id) SET i.total=IF(w.first_bucket IS NULL,i.total,i.reserved+i.sold),"
                            + " i.version=IF(w.first_bucket IS NULL,0,1),i.inventory_mode="
                            + "IF(w.first_bucket IS NULL,'SINGLE_ROW','BUCKETED'),i.updated_at=UTC_TIMESTAMP(6)");
                    sql.executeUpdate(
                            "INSERT INTO inventory_stock_ledger (ledger_id,sku_id,request_id,operation,bucket_no,"
                                    + "total_delta,reserved_delta,sold_delta,created_at)"
                                    + " SELECT CONCAT('migration-v10:',sku_id),sku_id,'migration-v10',"
                                    + "'MIGRATION_BASELINE',NULL,total,reserved,sold,UTC_TIMESTAMP(6) FROM " + BATCH);
                }
                db.commit();
                db.setAutoCommit(true);
                return count > 0;
            } catch (SQLException | RuntimeException ex) {
                db.rollback();
                throw ex;
            }
        }

        private void verifyOpenings(Statement sql) throws SQLException {
            reject(sql,
                    "SELECT i.sku_id FROM " + items + " i LEFT JOIN inventory_stock_ledger l"
                            + " ON l.ledger_id=CONCAT('migration-v10:',i.sku_id)"
                            + " WHERE l.ledger_id IS NULL OR l.sku_id<>i.sku_id OR l.request_id<>'migration-v10'"
                            + " OR l.operation<>'MIGRATION_BASELINE' OR l.bucket_no IS NOT NULL"
                            + " OR i.inventory_mode<>IF(EXISTS(SELECT 1 FROM " + buckets
                            + " b WHERE b.sku_id=i.sku_id),'BUCKETED','SINGLE_ROW')"
                            + " OR (i.inventory_mode='BUCKETED' AND i.total<>i.reserved+i.sold)"
                            + " OR i.version<>IF(i.inventory_mode='BUCKETED',1,0)"
                            + " OR EXISTS(SELECT 1 FROM inventory_stock_ledger x"
                            + " WHERE x.sku_id=i.sku_id AND x.ledger_id<>l.ledger_id)" + mismatch("total")
                            + mismatch("reserved") + mismatch("sold"),
                    "inventory opening balance mismatch");
        }

        private String mismatch(String field) {
            return " OR l." + field + "_delta<>i." + field + "+(SELECT COALESCE(SUM(b." + field + "),0) FROM " + buckets
                    + " b WHERE b.sku_id=i.sku_id)";
        }
    }
}
