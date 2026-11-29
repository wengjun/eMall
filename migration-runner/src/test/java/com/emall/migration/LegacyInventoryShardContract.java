package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.flywaydb.core.Flyway;

final class LegacyInventoryShardContract {
    static void exercise(String url, String user, String password) throws Exception {
        try (var admin = DriverManager.getConnection(url, "root", password); var sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE emall_inventory_06");
            sql.execute("GRANT ALL PRIVILEGES ON emall_inventory_06.* TO 'migration_user'@'%'");
        }
        var config = new MigrationRunnerProperties();
        config.setService("inventory");
        config.setDatabaseShardCount(8);
        config.setShards(List.of(6));
        config.setDefaultTableShardCount(2);
        config.setCreatePhysicalTables(true);
        config.setJdbcUrlTemplate(url.replace("/emall_product", "/{database}"));
        config.setUsername(user);
        config.setPassword(password);
        String scripts = "filesystem:" + Path.of("../inventory/src/main/resources/db/migration").toRealPath();
        config.setLocations(List.of(scripts));
        var normal = config.expandTargets().get(0);
        config.setInventoryV9WritersDrained(true);
        config.setApprovalReference("test-offline-recovery");
        var offline = config.expandTargets().get(0);
        var runner = new MigrationTargetExecutor();
        Flyway.configure().dataSource(normal.jdbcUrl(), user, password).locations(scripts).target("9").load().migrate();
        try (var db = DriverManager.getConnection(normal.jdbcUrl(), user, password); var sql = db.createStatement()) {
            seed(db, sql);
            assertThatThrownBy(() -> runner.execute(normal))
                    .hasRootCauseMessage("unrecognized missing column on inventory_item_01.inventory_mode");
            sql.execute("ALTER TABLE inventory_bucket_01 ENGINE=MyISAM");
            assertThatThrownBy(() -> runner.execute(offline))
                    .hasRootCauseMessage("offline inventory conversion requires InnoDB: inventory_bucket_01");
            sql.execute("ALTER TABLE inventory_bucket_01 ENGINE=InnoDB");
            sql.execute("CREATE TABLE inventory_item_02 LIKE inventory_item_01");
            assertThatThrownBy(() -> runner.execute(offline))
                    .hasRootCauseMessage("offline inventory plan excludes physical table inventory_item_02");
            sql.execute("DROP TABLE inventory_item_02");
            sql.execute("UPDATE inventory_bucket_01 SET reserved=3 WHERE sku_id=910001 AND bucket_no=0");
            assertThatThrownBy(() -> runner.execute(offline))
                    .hasRootCauseMessage("inventory counters do not reconcile with reservation history (key 910001)");
            sql.execute("UPDATE inventory_bucket_01 SET reserved=2 WHERE sku_id=910001 AND bucket_no=0");
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_item_01 WHERE inventory_mode='V9_PENDING'"))
                    .isEqualTo(257);
            sql.execute("INSERT INTO inventory_stock_ledger VALUES ('conflicting-origin',910001,'history',"
                    + "'MIGRATION_BASELINE',NULL,100,14,18,NOW(6))");
            assertThatThrownBy(() -> runner.execute(offline))
                    .hasRootCauseMessage("pending inventory SKU already has ledger entries (key 910001)");
            sql.execute("DELETE FROM inventory_stock_ledger WHERE ledger_id='conflicting-origin'");
            sql.execute("ALTER TABLE inventory_stock_ledger ADD CONSTRAINT fail_opening CHECK (sku_id<>910257)");
            assertThatThrownBy(() -> runner.execute(offline)).rootCause().hasMessageContaining("fail_opening");
            assertThat(
                    number(sql, "SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id BETWEEN 910001 AND 910257"))
                    .isEqualTo(256);
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_item_01 WHERE sku_id=910257 AND total=100"
                    + " AND inventory_mode='V9_PENDING'")).isOne();
            assertThat(number(sql, "SELECT total FROM inventory_bucket_01 WHERE sku_id=910257 AND bucket_no=0"))
                    .isEqualTo(30);
            assertThatThrownBy(() -> runner.execute(normal))
                    .hasRootCauseMessage("column drift on inventory_item_01.inventory_mode");
            sql.execute("ALTER TABLE inventory_stock_ledger DROP CHECK fail_opening");
            sql.execute("UPDATE inventory_stock_ledger SET sold_delta=19 WHERE ledger_id='migration-v10:910001'");
            assertThatThrownBy(() -> runner.execute(offline))
                    .hasRootCauseMessage("inventory opening balance mismatch (key 910001)");
            sql.execute("UPDATE inventory_stock_ledger SET sold_delta=18 WHERE ledger_id='migration-v10:910001'");
            runner.execute(offline);
            runner.execute(normal);
            runner.execute(offline);
            assertThat(PhysicalTableSchema.inspect(db, "inventory_item_01"))
                    .isEqualTo(PhysicalTableSchema.inspect(db, "inventory_item"));
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id BETWEEN 910001 AND 910257"
                    + " AND operation='MIGRATION_BASELINE'")).isEqualTo(257);
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_item_01 WHERE inventory_mode='SINGLE_ROW'"
                    + " AND version=0 AND total=7")).isEqualTo(254);
            assertThat(number(sql, "SELECT total_delta FROM inventory_stock_ledger WHERE sku_id=910127")).isEqualTo(14);
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_item_01 WHERE inventory_mode='BUCKETED'"
                    + " AND version=1 AND total=20 AND reserved=8 AND sold=12")).isEqualTo(2);
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_bucket_01 WHERE bucket_no=0 AND total=50"))
                    .isEqualTo(2);
            assertThat(number(sql, "SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id IN (910001,910257)"
                    + " AND total_delta=100 AND reserved_delta=14 AND sold_delta=18")).isEqualTo(2);
        }
    }

    private static long number(Statement sql, String query) throws SQLException {
        try (var rows = sql.executeQuery(query)) {
            assertThat(rows.next()).isTrue();
            return rows.getLong(1);
        }
    }

    private static void seed(Connection db, Statement sql) throws SQLException {
        for (String table : List.of("inventory_item", "inventory_bucket", "inventory_reservation")) {
            sql.execute("CREATE TABLE " + table + "_01 LIKE " + table);
        }
        try (var insert = db.prepareStatement(
                "INSERT INTO inventory_item_01(sku_id,total,reserved,sold,updated_at)" + " VALUES (?,7,0,0,NOW(6))")) {
            for (int id = 910001; id <= 910257; id++) {
                insert.setInt(1, id);
                insert.addBatch();
            }
            insert.executeBatch();
        }
        sql.execute("INSERT INTO inventory_bucket_01(sku_id,bucket_no,total,reserved,sold,updated_at) "
                + "VALUES (910127,4,10,0,0,NOW(6)),(910127,9,4,0,0,NOW(6))");
        for (long id : List.of(910001L, 910257L)) {
            sql.execute("UPDATE inventory_item_01 SET total=100,reserved=8,sold=12 WHERE sku_id=" + id);
            sql.execute("INSERT INTO inventory_bucket_01(sku_id,bucket_no,total,reserved,sold,updated_at) VALUES (" + id
                    + ",0,30,2,3,NOW(6)),(" + id + ",1,30,4,3,NOW(6))");
            for (var tier : List.of("NULL,8,'RESERVED'", "NULL,12,'CONFIRMED'", "0,2,'RESERVED'", "0,3,'CONFIRMED'",
                    "1,4,'RESERVED'", "1,3,'CONFIRMED'")) {
                sql.execute("INSERT INTO inventory_reservation_01(request_id,sku_id,bucket_no,quantity,status,reason,"
                        + "expires_at,created_at,updated_at) VALUES (UUID()," + id + "," + tier
                        + ",'test',NOW(6),NOW(6),NOW(6))");
            }
        }
    }
}
