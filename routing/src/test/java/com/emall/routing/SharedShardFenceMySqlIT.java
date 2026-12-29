package com.emall.routing;

import static com.emall.routing.SharedShardFence.Action.CHECK;
import static com.emall.routing.SharedShardFence.Action.FREEZE;
import static com.emall.routing.SharedShardFence.Action.INSTALL;
import static com.emall.routing.SharedShardFence.Action.REMOVE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties.KeyHash;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import com.emall.testsupport.MySqlContractDatabase;
import java.net.URI;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class SharedShardFenceMySqlIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    private static JdbcTemplate sql;
    private static JdbcTemplate admin;
    private static UUID server;

    @BeforeAll
    static void initialize() {
        var data = MYSQL.dataSource();
        sql = new JdbcTemplate(data);
        admin = new JdbcTemplate(new DriverManagerDataSource(data.getUrl(), "root", data.getPassword()));
        server = UUID.fromString(sql.queryForObject("SELECT @@GLOBAL.server_uuid", String.class));
        sql.execute("CREATE TABLE outbox_aggregate_sequence(aggregate_key VARCHAR(256) PRIMARY KEY,"
                + "aggregate_version BIGINT)");
        sql.execute("CREATE TABLE outbox_event(id BIGINT PRIMARY KEY,aggregate_type VARCHAR(32),payload TEXT,"
                + "status VARCHAR(32) DEFAULT 'NEW',claimed_until TIMESTAMP(6) NULL)");
        sql.execute("CREATE TABLE idempotency_record(id INT PRIMARY KEY,business_id VARCHAR(128),"
                + "business_type VARCHAR(64))");
        sql.execute("CREATE TABLE processed_message(message_id VARCHAR(128) PRIMARY KEY,shard_owner BIGINT)");
        sql.execute("CREATE TABLE consumed_aggregate_version(consumer_aggregate_id VARCHAR(320) PRIMARY KEY,"
                + "shard_owner BIGINT)");
        sql.execute("CREATE TABLE order_route_index(order_id BIGINT PRIMARY KEY,user_id BIGINT)");
        sql.execute("CREATE TABLE payment_route_index(payment_id BIGINT PRIMARY KEY,order_id BIGINT)");
        sql.execute("CREATE TABLE payment_refund_order(refund_id BIGINT PRIMARY KEY,payment_id BIGINT)");
        sql.execute("CREATE TABLE order_record_archive LIKE order_route_index");
        sql.execute("CREATE TABLE outbox_event_archive LIKE outbox_event");
        sql.execute("CREATE TABLE idempotency_record_archive LIKE idempotency_record");
        sql.execute("CREATE TABLE inventory_reservation_archive(id BIGINT PRIMARY KEY,sku_id BIGINT)");
        sql.execute("CREATE TABLE payment_order_archive LIKE payment_route_index");
        sql.execute("CREATE TABLE payment_ledger_entry_archive LIKE payment_route_index");
        sql.execute("CREATE TABLE payment_channel_statement_archive LIKE payment_refund_order");
        sql.execute("CREATE TABLE payment_reconciliation_record_archive LIKE payment_refund_order");
        sql.execute("CREATE TABLE inventory_stock_ledger(id BIGINT PRIMARY KEY,sku_id BIGINT,operation VARCHAR(32),"
                + "request_id VARCHAR(128))");
    }

    @Test
    void waitsForCommittedWritersButNotNeighboringOwnersAndFencesOldSnapshots() throws Exception {
        var f = product("live", KeyHash.MODULO_V1, 1);
        assertThat(f.run(INSTALL)).isEqualTo("CAPTURING");
        assertThat(f.run(INSTALL)).isEqualTo("CAPTURING");
        sql.update("INSERT INTO live VALUES (5,10),(6,20)");
        var pool = Executors.newSingleThreadExecutor();
        try (var writer = MYSQL.dataSource().getConnection();
                var stale = MYSQL.dataSource().getConnection();
                var write = writer.createStatement();
                var old = stale.createStatement()) {
            writer.setAutoCommit(false);
            stale.setAutoCommit(false);
            old.executeQuery("SELECT * FROM live").close();
            write.executeUpdate("INSERT INTO live VALUES(9,99)");
            writer.rollback();
            assertThat(f.keys()).containsExactly(5L);
            write.executeUpdate("UPDATE live SET qty=11 WHERE sku_id=5");
            var freeze = pool.submit(() -> f.run(FREEZE));
            awaitFenceLock();
            assertThat(sql.update("UPDATE live SET qty=21 WHERE sku_id=6")).isOne();
            assertThat(freeze.isDone()).isFalse();
            writer.commit();
            assertThat(freeze.get(5, TimeUnit.SECONDS)).isEqualTo("FROZEN");
            assertThatThrownBy(() -> old.executeUpdate("UPDATE live SET qty=99 WHERE sku_id=5"))
                    .isInstanceOfSatisfying(SQLException.class, e -> assertThat(e.getSQLState()).isEqualTo("45000"));
            stale.rollback();
        } finally {
            pool.shutdownNow();
        }
        assertThat(f.run(FREEZE)).isEqualTo("FROZEN");
        assertThat(f.run(CHECK)).isEqualTo("FROZEN");
        assertThatThrownBy(() -> sql.update("DELETE FROM live WHERE sku_id=5")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> sql.update("INSERT INTO live VALUES (10,1),(9,2)")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> sql.update("UPDATE live SET sku_id=9 WHERE sku_id=6")).hasMessageContaining("owner");
        assertThat(sql.queryForList("SELECT qty FROM live ORDER BY sku_id", Integer.class)).containsExactly(11, 21);
        assertThat(f.keys()).containsExactly(5L);
        assertThat(f.revision(5)).isEqualTo(2);
        assertThat(f.run(REMOVE)).isEqualTo("REMOVED");
        assertThat(sql.update("UPDATE live SET qty=12 WHERE sku_id=5")).isOne();
        assertThat(f.revision(5)).isEqualTo(2);
    }

    @Test
    void refusesAWriterInsteadOfWaitingForTheImporterWhileHoldingABusinessRow() throws Exception {
        var f = product("contended", KeyHash.MODULO_V1, 1);
        f.run(INSTALL);
        sql.update("INSERT INTO contended VALUES(5,10),(6,20)");
        f.run(FREEZE);
        var fence = f.fence(server);
        try (var importer = fence.open();
                var copy = importer.createStatement();
                var writer = MYSQL.dataSource().getConnection();
                var update = writer.createStatement()) {
            importer.setAutoCommit(false);
            assertThat(fence.beginImport(importer)).isTrue();
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM emall_shard_import", Integer.class)).isZero();
            update.execute("SET SESSION innodb_lock_wait_timeout=1");
            assertThatThrownBy(() -> update.executeUpdate("UPDATE contended SET qty=99 WHERE sku_id=5"))
                    .matches(com.emall.common.sharding.ShardWriteFencedException::isDatabaseFence);
            assertThat(update.executeUpdate("UPDATE contended SET qty=21 WHERE sku_id=6")).isOne();
            assertThat(copy.executeUpdate("UPDATE contended SET qty=qty+1 WHERE sku_id=5")).isOne();
            importer.rollback();
            assertThatThrownBy(() -> copy.executeUpdate("UPDATE contended SET qty=99 WHERE sku_id=5"))
                    .matches(com.emall.common.sharding.ShardWriteFencedException::isDatabaseFence);
            assertThat(fence.beginImport(importer)).isTrue();
            assertThat(copy.executeUpdate("UPDATE contended SET qty=qty+1 WHERE sku_id=5")).isOne();
            fence.endImport(importer, true);
            importer.commit();
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM emall_shard_import", Integer.class)).isZero();
            assertThatThrownBy(() -> copy.executeUpdate("UPDATE contended SET qty=99 WHERE sku_id=5"))
                    .matches(com.emall.common.sharding.ShardWriteFencedException::isDatabaseFence);
        }
        assertThat(sql.queryForList("SELECT qty FROM contended ORDER BY sku_id", Integer.class)).containsExactly(11,
                21);
        f.run(REMOVE);
    }

    @Test
    void freezeSeesTheOutboxClaimCommittedDuringItsLockWait() throws Exception {
        var f = product("publishing", KeyHash.MODULO_V1, 1);
        f.run(INSTALL);
        var pool = Executors.newSingleThreadExecutor();
        try (var writer = MYSQL.dataSource().getConnection(); var insert = writer.createStatement()) {
            writer.setAutoCommit(false);
            insert.executeUpdate("""
                    INSERT INTO publishing_events VALUES
                        (1,'Product','5','PROCESSING',CURRENT_TIMESTAMP(6)+INTERVAL 5 MINUTE)
                    """);
            var freeze = pool.submit(() -> f.run(FREEZE));
            awaitFenceLock();
            writer.commit();
            assertThatThrownBy(() -> freeze.get(5, TimeUnit.SECONDS))
                    .hasRootCauseMessage("outbox delivery is still in flight or missing its lease deadline");
            assertThat(f.run(CHECK)).isEqualTo("CAPTURING");
            assertThat(sql.update("UPDATE publishing_events SET status='PUBLISHED',claimed_until=NULL")).isOne();
            assertThat(f.run(FREEZE)).isEqualTo("FROZEN");
        } finally {
            pool.shutdownNow();
        }
        f.run(REMOVE);
    }

    private void awaitFenceLock() {
        Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> admin.queryForObject("""
                SELECT COUNT(*) FROM performance_schema.data_lock_waits w
                JOIN performance_schema.data_locks l ON w.REQUESTING_ENGINE_LOCK_ID=l.ENGINE_LOCK_ID
                WHERE l.OBJECT_SCHEMA=DATABASE() AND l.OBJECT_NAME='emall_shard_fence'
                """, Integer.class) > 0);
    }

    @Test
    void mirrorsJavaMixedHashForLargeIdsAndKeepsTombstones() throws Exception {
        var f = product("mixed", KeyHash.MIX64_V2, 1);
        f.run(INSTALL);
        long[] ids = LongStream
                .concat(LongStream.range(1, 129), LongStream.of(9007199254740993L, Long.MAX_VALUE, Long.MAX_VALUE - 1))
                .toArray();
        var values = new StringBuilder();
        for (long id : ids) {
            if (!values.isEmpty()) {
                values.append(',');
            }
            values.append('(').append(id).append(",1)");
        }
        sql.update("INSERT INTO mixed VALUES " + values);
        var expected = LongStream.of(ids).filter(id -> f.layout.virtualShard(id) == f.shard).boxed().toList();
        assertThat(f.keys()).containsExactlyElementsOf(expected);
        assertThat(expected).contains(Long.MAX_VALUE);
        long key = expected.get(0);
        sql.update("DELETE FROM mixed WHERE sku_id=?", key);
        sql.update("INSERT INTO mixed_events(id,aggregate_type,aggregate_id) VALUES (1,'Product',?)",
                Long.toString(key));
        assertThat(f.revision(key)).isEqualTo(3);
        for (String invalid : List.of("01", "+1", "9223372036854775808", "0", "1 ", "-1")) {
            assertThatThrownBy(() -> sql.update(
                    "INSERT INTO mixed_events(id,aggregate_type,aggregate_id) " + "VALUES (2,'Product',?)", invalid))
                    .hasMessageContaining("owner");
        }
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM mixed_events", Integer.class)).isOne();
        f.run(REMOVE);
    }

    @Test
    void freezesAndReleasesTwoSlicesOfTheSameInventoryTablesIndependently() throws Exception {
        var mapping = Map.of("inventory_item", table("items"), "inventory_bucket", table("buckets"),
                "inventory_reservation", table("reservations"));
        for (var table : mapping.values()) {
            sql.execute("CREATE TABLE " + table.tablePrefix() + "(id BIGINT PRIMARY KEY,sku_id BIGINT,qty INT)");
        }
        var layout = layout(KeyHash.MODULO_V1, mapping);
        var first = new Fixture("inventory", 1, layout);
        var second = new Fixture("inventory", 2, layout);
        first.run(INSTALL);
        second.run(INSTALL);
        for (var table : mapping.values()) {
            sql.update("INSERT INTO " + table.tablePrefix() + " VALUES(1,5,100),(2,6,200)");
        }
        assertThat(first.keys()).containsExactly(5L);
        assertThat(second.keys()).containsExactly(6L);
        assertThat(first.revision(5)).isEqualTo(3);
        first.run(FREEZE);
        assertThatThrownBy(() -> sql.update("UPDATE reservations SET qty=1 WHERE id=1")).hasMessageContaining("fenced");
        assertThat(sql.update("UPDATE buckets SET qty=5 WHERE id=2")).isOne();
        assertThat(second.revision(6)).isEqualTo(4);
        second.run(FREEZE);
        first.run(REMOVE);
        assertThat(sql.update("UPDATE items SET qty=1 WHERE id=1")).isOne();
        assertThatThrownBy(() -> sql.update("DELETE FROM items WHERE id=2")).hasMessageContaining("fenced");
        assertThat(second.run(CHECK)).isEqualTo("FROZEN");
    }

    @Test
    void fencesPaymentReconciliationByOrderInsteadOfPaymentId() throws Exception {
        var mapping = Map.of("payment_order", table("payments"), "payment_ledger_entry", table("ledger"),
                "payment_channel_statement", table("statements"), "payment_reconciliation_record", table("checks"));
        sql.execute("CREATE TABLE payments(payment_id BIGINT PRIMARY KEY,order_id BIGINT)");
        sql.execute("CREATE TABLE ledger(id BIGINT PRIMARY KEY,order_id BIGINT)");
        sql.execute("CREATE TABLE statements(id BIGINT PRIMARY KEY,payment_id BIGINT)");
        sql.execute("CREATE TABLE checks(id BIGINT PRIMARY KEY,payment_id BIGINT)");
        var f = new Fixture("payment", 1, layout(KeyHash.MODULO_V1, mapping));
        f.run(INSTALL);
        sql.update("INSERT INTO payments VALUES(10,5),(9,6)");
        sql.update("INSERT INTO statements VALUES(1,10),(2,9)");
        sql.update("INSERT INTO checks VALUES(1,10),(2,9)");
        sql.update("INSERT INTO ledger VALUES(1,5),(2,6)");
        assertThat(f.keys()).containsExactly(5L);
        assertThat(f.revision(5)).isEqualTo(4);
        assertThatThrownBy(() -> sql.update("UPDATE payments SET payment_id=11 WHERE payment_id=10"))
                .hasMessageContaining("orphan");
        f.run(FREEZE);
        assertThatThrownBy(() -> sql.update("DELETE FROM checks WHERE id=1")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> sql.update("DELETE FROM statements WHERE id=1")).hasMessageContaining("fenced");
        assertThat(sql.update("DELETE FROM checks WHERE id=2")).isOne();
    }

    @Test
    void resolvesChildAndEventOwnersAndPreventsOrphaningFrozenRows() throws Exception {
        sql.execute("CREATE TABLE orders(order_id BIGINT PRIMARY KEY,user_id BIGINT)");
        sql.execute("CREATE TABLE saga(id BIGINT PRIMARY KEY,user_id BIGINT)");
        sql.execute("CREATE TABLE confirmation(order_id BIGINT PRIMARY KEY,amount INT)");
        sql.execute("CREATE TABLE events(id BIGINT PRIMARY KEY,aggregate_type VARCHAR(30),payload TEXT,"
                + "status VARCHAR(32) DEFAULT 'NEW',claimed_until TIMESTAMP(6) NULL)");
        var f = new Fixture("order", 1,
                layout(KeyHash.MODULO_V1, Map.of("order_record", table("orders"), "order_create_saga", table("saga"),
                        "order_payment_confirmation", table("confirmation"), "outbox_event", table("events"))));
        f.run(INSTALL);
        sql.update("INSERT INTO orders VALUES(10,5),(11,6)");
        sql.update("INSERT INTO confirmation VALUES(10,200),(11,300)");
        sql.update("INSERT INTO events(id,aggregate_type,payload) VALUES(1,'Order',JSON_OBJECT('userId',5))");
        assertThat(f.revision(5)).isEqualTo(3);
        assertThatThrownBy(() -> sql.update("DELETE FROM orders WHERE order_id=10")).hasMessageContaining("orphan");
        assertThatThrownBy(() -> sql.update("INSERT INTO confirmation VALUES(999,1)")).hasMessageContaining("owner");
        f.run(FREEZE);
        assertThatThrownBy(() -> sql.update("UPDATE confirmation SET amount=20 WHERE order_id=10"))
                .hasMessageContaining("fenced");
        assertThatThrownBy(() -> sql.update("DELETE FROM events WHERE id=1")).hasMessageContaining("fenced");
        assertThat(sql.update("UPDATE confirmation SET amount=20 WHERE order_id=11")).isOne();
        assertThat(f.keys()).containsExactly(5L);
    }

    @Test
    void refusesWrongServerIncompleteOrAlteredTriggersAndMissingFence() throws Exception {
        var f = product("broken", KeyHash.MODULO_V1, 2);
        assertThatThrownBy(() -> f.fence(UUID.randomUUID()).run(INSTALL, () -> {
        })).hasMessageContaining("approved writable source");
        f.run(INSTALL);
        var trigger = sql.queryForObject("""
                SELECT TRIGGER_NAME FROM information_schema.TRIGGERS WHERE TRIGGER_SCHEMA=DATABASE()
                    AND EVENT_OBJECT_TABLE='broken' AND EVENT_MANIPULATION='DELETE'
                """, String.class);
        admin.execute("DROP TRIGGER `" + trigger + "`");
        assertThatThrownBy(() -> f.run(FREEZE)).hasMessageContaining("incomplete");
        f.run(INSTALL);
        admin.execute("DROP TRIGGER `" + trigger + "`");
        admin.execute("CREATE TRIGGER `" + trigger + "` AFTER DELETE ON broken FOR EACH ROW SET @unused=1");
        assertThatThrownBy(() -> f.run(FREEZE)).hasMessageContaining("definition");
        assertThatThrownBy(() -> f.run(INSTALL)).hasMessageContaining("definition");
        admin.update("DELETE FROM emall_shard_fence WHERE migration_id=?", f.id);
        assertThatThrownBy(() -> sql.update("INSERT INTO broken VALUES(6,1)")).hasMessageContaining("fenced");
        assertThat(sql.update("INSERT INTO broken VALUES(7,1)")).isOne();
    }

    @Test
    void rollsBackTheFreezeIfTheDirectoryChangesBeforeCommit() throws Exception {
        var f = product("changing", KeyHash.MODULO_V1, 3);
        f.run(INSTALL);
        admin.execute("CREATE UNIQUE INDEX unsafe ON emall_shard_delta ((IF(owner_id=1048583,owner_id,NULL)))");
        try {
            assertThatThrownBy(() -> admin.update("INSERT INTO emall_shard_delta(migration_id,owner_id,revision) "
                    + "VALUES(UUID(),1048583,1),(UUID(),1048583,1)")).hasMessageContaining("Duplicate");
            assertThatThrownBy(() -> f.run(FREEZE)).hasMessageContaining("control table definition");
            assertThatThrownBy(() -> f.run(INSTALL)).hasMessageContaining("control table definition");
        } finally {
            admin.execute("ALTER TABLE emall_shard_delta DROP INDEX unsafe");
        }
        var checks = new AtomicInteger();
        assertThatThrownBy(() -> f.fence(server).run(FREEZE, () -> {
            if (checks.incrementAndGet() == 2) {
                throw new IllegalStateException("witness changed");
            }
        })).hasMessageContaining("witness changed");
        assertThat(f.run(CHECK)).isEqualTo("CAPTURING");
        sql.update("INSERT INTO changing VALUES(7,1)");
        assertThat(f.keys()).containsExactly(7L);
    }

    private Fixture product(String name, KeyHash algorithm, int shard) {
        sql.execute("CREATE TABLE " + name + "(sku_id BIGINT PRIMARY KEY,qty INT)");
        sql.execute("CREATE TABLE " + name + "_events(id BIGINT PRIMARY KEY,aggregate_type TEXT,aggregate_id TEXT,"
                + "status VARCHAR(32) DEFAULT 'NEW',claimed_until TIMESTAMP(6) NULL)");
        return new Fixture("product", shard,
                layout(algorithm, Map.of("product", table(name), "outbox_event", table(name + "_events"))));
    }

    private ShardBaseLayout.Table table(String name) {
        return new ShardBaseLayout.Table(name, 1);
    }

    private ShardBaseLayout layout(KeyHash algorithm, Map<String, ShardBaseLayout.Table> tables) {
        return new ShardBaseLayout(4, algorithm, "src", 1, "region", "cell", Map.of(), tables);
    }

    private record Fixture(String namespace, int shard, ShardBaseLayout layout, String id) {
        Fixture(String namespace, int shard, ShardBaseLayout layout) {
            this(namespace, shard, layout, UUID.randomUUID().toString());
        }

        SharedShardFence fence(UUID identity) {
            var source = layout.placement(shard);
            var target = new PhysicalShardPlacement("dest", 1, "region", "cell", source.physicalTables());
            var placement = new VirtualShardPlacement(namespace, shard, 2, 1, ShardMigrationState.PREPARING, source,
                    target, null, Instant.EPOCH, id);
            var data = MYSQL.dataSource();
            var endpoint = new Endpoint(namespace, shard, source, identity, "127.0.0.1",
                    URI.create(data.getUrl().substring(5)).getPort(), "emall_contract", "root", data.getPassword());
            return new SharedShardFence(endpoint, placement, layout);
        }

        String run(SharedShardFence.Action action) throws SQLException {
            return fence(server).run(action, () -> {
            });
        }

        List<Long> keys() {
            return sql.queryForList("SELECT owner_id FROM emall_shard_delta WHERE migration_id=? ORDER BY owner_id",
                    Long.class, id);
        }

        int revision(long owner) {
            return sql.queryForObject("SELECT revision FROM emall_shard_delta WHERE migration_id=? AND owner_id=?",
                    Integer.class, id, owner);
        }
    }
}
