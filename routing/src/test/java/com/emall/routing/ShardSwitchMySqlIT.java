package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.HttpVirtualShardPlacementProvider;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.PlacementTestClock;
import com.emall.common.sharding.ShardAccessMode;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.sharding.ShardWriteFencedException;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.testsupport.LocalMySql;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
class ShardSwitchMySqlIT {
    private static final String[] ROUTER = {"server.port=0", "server.address=127.0.0.1",
            "emall.internal.operations-token=switch-token",
            "spring.datasource.url=jdbc:h2:mem:switch_directory;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
            "spring.datasource.username=sa", "spring.datasource.password=",
            "spring.datasource.driver-class-name=org.h2.Driver", "spring.flyway.enabled=true",
            "emall.routing.witness.url=jdbc:h2:mem:switch_witness;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "emall.routing.witness.username=sa", "spring.cloud.nacos.discovery.enabled=false",
            "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
            "emall.routing.switch-check.max-rows=100006", "emall.routing.virtual-shard-migration.virtual-shard-count=1",
            "emall.routing.virtual-shard-migration.mapping-cache-ttl=1ms",
            "emall.routing.virtual-shard-migration.minimum-cutover-delay=2ms"};
    private static final ShardBaseLayout BASE = new ShardBaseLayout(1, ShardRoutingProperties.KeyHash.MODULO_V1,
            "current_db", 1, "region", "cell-a", Map.of(),
            Map.of("orders", new ShardBaseLayout.Table("orders", 1), "outbox", new ShardBaseLayout.Table("outbox", 1)));
    private static final PhysicalShardPlacement TARGET =
            new PhysicalShardPlacement("next_db", 1, "region", "cell-b", BASE.placement(0).physicalTables());
    private static final String FREEZE = "SET GLOBAL super_read_only=ON";
    @TempDir
    static Path work;
    private static LocalMySql oldServer;
    private static LocalMySql newServer;
    private static DirectoryMySqlNode source;
    private static DirectoryMySqlNode replica;
    private VirtualShardMigrationService migrations;
    private final PlacementTestClock clock = new PlacementTestClock();
    private List<HttpVirtualShardPlacementProvider> writers;

    @BeforeAll
    static void start() throws Exception {
        WitnessFixture.initialize("jdbc:h2:mem:switch_witness;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", BASE, "order");
        var home = Path.of(System.getProperty("emall.mysql.home"));
        oldServer = new LocalMySql(home, Files.createDirectory(work.resolve("primary")), "emall_trade", "app");
        newServer = new LocalMySql(home, Files.createDirectory(work.resolve("replica")), "emall_trade", "app");
        oldServer.start(51);
        newServer.start(52);
        source = new DirectoryMySqlNode(oldServer);
        replica = new DirectoryMySqlNode(newServer);
        for (var server : new LocalMySql[]{oldServer, newServer}) {
            try (var admin = java.sql.DriverManager.getConnection(server.url(), "root", server.password());
                    var statement = admin.createStatement()) {
                statement.execute("SET SESSION sql_log_bin=0");
                statement.execute("CREATE USER 'audit'@'%' IDENTIFIED BY '" + server.password() + "'");
                statement.execute("GRANT REPLICATION CLIENT ON *.* TO 'audit'@'%'");
                statement.execute("GRANT SELECT ON performance_schema.data_locks TO 'audit'@'%'");
                statement.execute("GRANT SELECT ON emall_trade.* TO 'audit'@'%'");
            }
        }
        newServer.follow(oldServer);
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (newServer != null) {
                newServer.close();
            }
        } finally {
            if (oldServer != null) {
                oldServer.close();
            }
        }
    }

    private static ConfigurableApplicationContext router(int segmentRows) {
        Map<String, Object> settings = new HashMap<>();
        settings.put("emall.routing.switch-check.segment-rows", segmentRows);
        addEndpoint(settings, 0, BASE.placement(0), source, oldServer);
        addEndpoint(settings, 1, TARGET, replica, newServer);
        return new SpringApplicationBuilder(RoutingApplication.class).initializers(context -> {
            TestPropertyValues.of(ROUTER).applyTo(context);
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("switch", settings));
        }).run();
    }

    private static void addEndpoint(Map<String, Object> settings, int index, PhysicalShardPlacement placement,
            DirectoryMySqlNode node, LocalMySql server) {
        var prefix = "emall.routing.switch-check.endpoints[" + index + "].";
        settings.put(prefix + "namespace", "order");
        settings.put(prefix + "virtual-shard", 0);
        settings.put(prefix + "placement.database-name", placement.databaseName());
        settings.put(prefix + "placement.database-index", placement.databaseIndex());
        settings.put(prefix + "placement.region-id", placement.regionId());
        settings.put(prefix + "placement.cell-id", placement.cellId());
        placement.physicalTables()
                .forEach((table, name) -> settings.put(prefix + "placement.physical-tables." + table, name));
        settings.put(prefix + "server-uuid", node.string("SELECT @@server_uuid"));
        settings.put(prefix + "host", "127.0.0.1");
        settings.put(prefix + "port", node.string("SELECT @@port"));
        settings.put(prefix + "schema", "emall_trade");
        settings.put(prefix + "username", "audit");
        settings.put(prefix + "password", server.password());
    }

    private static HttpVirtualShardPlacementProvider client(ConfigurableApplicationContext router,
            PlacementTestClock clock) {
        var properties = new ShardRoutingProperties();
        properties.setEnabled(true);
        properties.setVirtualShardCount(1);
        properties.setDatabasePrefix(BASE.databasePrefix());
        properties.setDefaultRegionId(BASE.defaultRegionId());
        properties.setTables(Map.of("orders", new ShardRoutingProperties.TableRule("orders", 1), "outbox",
                new ShardRoutingProperties.TableRule("outbox", 1)));
        int port = router.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
        return clock.client("http://127.0.0.1:" + port, "switch-token", properties, Duration.ofMillis(1));
    }

    @Test
    void drainsAnOpenWriterAndRechecksDataAndGtidInBothDirections() throws Exception {
        try (var first = router(4_096); var second = router(1_000)) {
            migrations = first.getBean(VirtualShardMigrationService.class);
            writers = List.of(client(first, clock), client(second, clock));
            exerciseSwitch(second.getBean(VirtualShardMigrationService.class));
            var audit = first.getBean(JdbcTemplate.class);
            for (String state : List.of("OBSERVING", "ROLLED_BACK")) {
                assertThat(audit.queryForObject("SELECT COUNT(*) FROM virtual_shard_migration_audit WHERE to_state=?",
                        Integer.class, state)).isOne();
            }
        }
    }

    private void exerciseSwitch(VirtualShardMigrationService peer) throws Exception {
        source.admin.execute("""
                CREATE TABLE orders(id BIGINT PRIMARY KEY, price DECIMAL(20,2), note VARBINARY(32),
                                    KEY idx_price(price), UNIQUE KEY uq_price_note(price,note))
                """);
        source.admin.execute("CREATE TABLE outbox(shard INT, id BIGINT UNSIGNED, payload TEXT, PRIMARY KEY(id,shard))");
        source.admin.execute("CREATE TABLE outbox_aggregate_sequence (id INT PRIMARY KEY, version BIGINT NOT NULL)");
        replica.awaitExecuted(source.string("SELECT @@GLOBAL.gtid_executed"));
        assertThat(compare(1, 1).rows()).isZero();
        requireFullVisibility();
        source.admin.update("INSERT INTO outbox_aggregate_sequence VALUES(1, 17)");
        source.admin.update("INSERT INTO orders VALUES(1,90071992547409.91,NULL)");
        source.admin.update("INSERT INTO outbox VALUES(0,1,'paid')");
        // The cursor crosses both components of a key whose leading value exceeds
        // Long.MAX_VALUE.
        assertThat(source.admin.update("""
                INSERT INTO outbox(shard, id, payload)
                WITH RECURSIVE seq(n) AS (SELECT 0 UNION ALL SELECT n+1 FROM seq WHERE n<999)
                SELECT s.n, 9223372036854775808 + g.n, CONCAT('event:', g.n, ':', s.n)
                  FROM seq g CROSS JOIN seq s WHERE g.n < 100
                """)).isEqualTo(100_000);
        replica.awaitExecuted(source.string("SELECT @@GLOBAL.gtid_executed"));
        replica.admin.execute("STOP REPLICA");
        assertWriters(BASE.placement(0));
        var frozen = begin();
        assertFrozen();
        long version = frozen.mappingVersion();
        var fabricated = new VirtualShardMigrationEvidence("claimed", 1L, 1L, "same", "same", 0L,
                new VirtualShardMigrationEvidence.Fence(frozen.migrationId(), version, Instant.now(), true));
        assertThatThrownBy(() -> promote(version, fabricated)).hasMessageContaining("write fence");
        assertThat(migrations.resolve("order", 0)).contains(frozen);
        source.admin.update("INSERT INTO orders VALUES(2, 1.23, X'0001')");
        int committed = freezeDuringWrite(version);
        assertThatThrownBy(() -> migrations.collect("order", 0, version)).hasMessageContaining("missing source");
        catchUp(replica, source);
        var proof = migrations.collect("order", 0, version);
        int total = 100_004 + committed;
        assertThat(proof.sourceRowCount()).isEqualTo(total);
        assertThat(replica.string("SELECT COUNT(*) FROM orders WHERE id=4")).isEqualTo(Integer.toString(committed));
        assertThat(replica.string("SELECT HEX(note) FROM orders WHERE id=2")).isEqualTo("0001");
        assertThat(compare(total, 1_000)).isEqualTo(new MySqlShardDigest(total, proof.sourceChecksum()));
        assertThatThrownBy(() -> compare(total - 1, 8_192)).hasMessageContaining("row budget");
        unlogged(replica, "UPDATE outbox_aggregate_sequence SET version=16 WHERE id=1", 1);
        assertThatThrownBy(() -> promote(version, proof)).hasMessageContaining("checksums differ");
        unlogged(replica, "UPDATE outbox_aggregate_sequence SET version=17 WHERE id=1", 1);
        unlogged(replica, "CREATE TABLE stray(id INT PRIMARY KEY)", 0);
        assertThatThrownBy(() -> promote(version, proof)).hasMessageContaining("inventories differ");
        unlogged(replica, "DROP TABLE stray", 0);
        String lastRow = " WHERE id=9223372036854775907 AND shard=999";
        unlogged(replica, "UPDATE outbox SET payload='changed'" + lastRow, 1);
        assertThatThrownBy(() -> promote(version, proof)).hasMessageContaining("checksums differ");
        assertThat(migrations.resolve("order", 0)).contains(frozen);
        unlogged(replica, "UPDATE outbox SET payload='event:99:999'" + lastRow, 1);
        assertThat(proof.sourceChecksum()).matches("[0-9a-f]{64}");
        assertThat(proof.copyCursor()).startsWith("gtid-sha256:");
        assertThatThrownBy(() -> promote(version, fabricated)).hasMessageContaining("current database snapshot");

        // Leave row counts and GTIDs unchanged, like a filtered or out-of-band update.
        unlogged(replica, "ALTER TABLE orders DROP INDEX uq_price_note", 0);
        assertThatThrownBy(() -> promote(version, proof)).hasMessageContaining("checksums differ");
        assertThat(migrations.resolve("order", 0)).contains(frozen);
        unlogged(replica, "ALTER TABLE orders ADD UNIQUE KEY uq_price_note(price,note)", 0);
        unlogged(replica, "UPDATE orders SET note=X'' WHERE id=1", 1);
        assertThatThrownBy(() -> promote(version, proof)).hasMessageContaining("checksums differ");
        assertThat(migrations.resolve("order", 0)).contains(frozen);
        unlogged(replica, "UPDATE orders SET note=NULL WHERE id=1", 1);
        var next = racePromotion(peer, version, proof);
        assertThat(next.epoch()).isEqualTo(2);
        assertThat(next.mappingVersion()).isEqualTo(version + 1);
        assertThat(peer.resolve("order", 0)).contains(next);
        assertThat(migrations.resolve("order", 0)).contains(next);
        assertWriters(TARGET);
        assertThat(next.primary()).isEqualTo(TARGET);
        assertNoWrites(source);
        assertNoWrites(replica);
        replica.admin.execute("RESET REPLICA ALL");
        replica.admin.execute("SET GLOBAL read_only=OFF");
        oldServer.follow(newServer);
        replica.admin.update("UPDATE outbox SET payload='confirmed' WHERE id=1");
        source.awaitExecuted(replica.string("SELECT @@GLOBAL.gtid_executed"));
        source.admin.execute("STOP REPLICA");
        replica.admin.update("INSERT INTO outbox VALUES(0,2,'refund')");
        var reverse = peer.rollback("order", 0, next.mappingVersion(), null, "ops");
        Thread.sleep(10);
        assertFrozen();
        replica.admin.execute(FREEZE);
        assertThatThrownBy(() -> migrations.rollback("order", 0, reverse.mappingVersion(), proof, "ops"))
                .hasMessageContaining("post-fence");
        assertThatThrownBy(() -> migrations.collect("order", 0, reverse.mappingVersion()))
                .hasMessageContaining("missing source");
        catchUp(source, replica);
        var reverseProof = migrations.collect("order", 0, reverse.mappingVersion());
        assertThat(reverseProof.sourceRowCount()).isEqualTo(total + 1L);
        assertThat(reverseProof.copyCursor()).isNotEqualTo(proof.copyCursor());
        var restored = peer.rollback("order", 0, reverse.mappingVersion(), reverseProof, "ops");
        assertWriters(BASE.placement(0));
        assertThat(restored.primary()).isEqualTo(BASE.placement(0));
        assertThat(restored.epoch()).isEqualTo(3);
        assertNoWrites(replica);
        source.admin.execute("RESET REPLICA ALL");
        source.admin.execute("SET GLOBAL read_only=OFF");
        assertThat(source.string("SELECT payload FROM outbox WHERE id=2")).isEqualTo("refund");
        assertThat(source.admin.update("INSERT INTO orders VALUES (3, 4.20, NULL)")).isOne();
        assertThatThrownBy(() -> migrations.collect("order", 0, restored.mappingVersion()))
                .hasMessageContaining("frozen migration");
    }

    private void assertWriters(PhysicalShardPlacement expected) {
        clock.advance(Duration.ofMillis(1));
        for (var client : writers) {
            assertThat(client.resolve("order", 0, ShardAccessMode.WRITE).primary()).isEqualTo(expected);
            assertThat(client.activePhysicalPlacements("order", "outbox", ShardAccessMode.WRITE))
                    .containsExactly(expected);
        }
    }

    private void assertFrozen() {
        clock.advance(Duration.ofMillis(1));
        for (var client : writers) {
            assertThatThrownBy(() -> client.resolve("order", 0, ShardAccessMode.WRITE))
                    .isInstanceOf(ShardWriteFencedException.class);
            assertThat(client.activePhysicalPlacements("order", "outbox", ShardAccessMode.WRITE)).isEmpty();
        }
    }

    private VirtualShardPlacement racePromotion(VirtualShardMigrationService peer, long version,
            VirtualShardMigrationEvidence proof) throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        try {
            var attempts = List.of(migrations, peer).stream().map(service -> pool.submit(() -> {
                start.await(5, TimeUnit.SECONDS);
                try {
                    return service.advance("order", 0, version, ShardMigrationState.OBSERVING, proof, "ops");
                } catch (BusinessException rejected) {
                    assertThat(rejected.errorCode()).isIn(ErrorCode.CONFLICT, ErrorCode.DOWNSTREAM_UNAVAILABLE);
                    return null;
                }
            })).toList();
            var left = attempts.get(0).get(45, TimeUnit.SECONDS);
            var right = attempts.get(1).get(45, TimeUnit.SECONDS);
            assertThat(new VirtualShardPlacement[]{left, right}).containsOnlyOnce((VirtualShardPlacement) null);
            return left != null ? left : right;
        } finally {
            pool.shutdownNow();
        }
    }

    private void requireFullVisibility() throws SQLException {
        try (var root = java.sql.DriverManager.getConnection(oldServer.url(), "root", oldServer.password());
                var ddl = root.createStatement()) {
            ddl.execute("SET SESSION sql_log_bin=0");
            ddl.execute("CREATE USER 'partial'@'%' IDENTIFIED BY '" + oldServer.password() + "'");
            ddl.execute("GRANT SELECT ON emall_trade.orders TO 'partial'@'%'");
            ddl.execute("GRANT SELECT ON emall_trade.outbox TO 'partial'@'%'");
        }
        try (var partial = java.sql.DriverManager.getConnection(oldServer.url(), "partial", oldServer.password());
                var full = java.sql.DriverManager.getConnection(newServer.url(), "audit", newServer.password())) {
            assertThatThrownBy(() -> MySqlShardDigest.compare(partial, full, TARGET.physicalTables(), 1, 1,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(5))).hasMessageContaining("schema SELECT");
        }
    }

    private MySqlShardDigest compare(int budget, int segmentRows) throws SQLException {
        try (var left = java.sql.DriverManager.getConnection(oldServer.url(), "audit", oldServer.password());
                var right = java.sql.DriverManager.getConnection(newServer.url(), "audit", newServer.password())) {
            return MySqlShardDigest.compare(left, right, TARGET.physicalTables(), budget, segmentRows,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
        }
    }

    private VirtualShardPlacement promote(long version, VirtualShardMigrationEvidence proof) {
        return migrations.advance("order", 0, version, ShardMigrationState.OBSERVING, proof, "ops");
    }

    private VirtualShardPlacement begin() throws InterruptedException {
        var current = migrations.start("order", 0, BASE.placement(0), TARGET, 1L, "ops");
        var copy = new VirtualShardMigrationEvidence("initial", 2L, 2L, "v1", "v1", 0L, null);
        for (var state : new ShardMigrationState[]{ShardMigrationState.COPYING, ShardMigrationState.CATCHING_UP,
                ShardMigrationState.VERIFYING, ShardMigrationState.CUTOVER_PENDING}) {
            current = migrations.advance("order", 0, current.mappingVersion(), state, copy, "ops");
        }
        Thread.sleep(10);
        return current;
    }

    private int freezeDuringWrite(long version) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try (var transaction = source.app.getConnection(); var write = transaction.createStatement()) {
            transaction.setAutoCommit(false);
            write.executeUpdate("INSERT INTO orders VALUES(4, 0.31, NULL)");
            try (var check = java.sql.DriverManager.getConnection(oldServer.url(), "audit", oldServer.password())) {
                assertThatThrownBy(() -> MySqlShardSwitchVerifier.requireDrained(check))
                        .hasMessageContaining("in-flight writers");
            }
            var barrier = worker.submit(() -> source.admin.execute(FREEZE));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline && !barrier.isDone()
                    && source.admin.queryForObject("SELECT COUNT(*) FROM information_schema.processlist WHERE info=?",
                            Integer.class, FREEZE) == 0) {
                Thread.sleep(10);
            }
            assertThat(System.nanoTime()).isLessThan(deadline);
            if (barrier.isDone()) {
                barrier.get();
                assertThat(source.string("SELECT @@GLOBAL.super_read_only")).isEqualTo("1");
                assertThatThrownBy(() -> migrations.collect("order", 0, version))
                        .hasMessageContaining("in-flight writers");
            }
            int committed;
            try {
                transaction.commit();
                committed = 1;
            } catch (SQLException rejected) {
                assertThat(rejected.getMessage()).contains("read-only");
                transaction.rollback();
                committed = 0;
            }
            barrier.get(5, TimeUnit.SECONDS);
            assertThat(source.string("SELECT COUNT(*) FROM orders WHERE id=4")).isEqualTo(Integer.toString(committed));
            assertThatThrownBy(() -> write.executeUpdate("UPDATE orders SET price=0 WHERE id=2"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("read-only");
            return committed;
        } finally {
            worker.shutdownNow();
        }
    }

    private void assertNoWrites(DirectoryMySqlNode node) throws SQLException {
        try (var connection = node.app.getConnection(); var statement = connection.createStatement()) {
            assertThatThrownBy(() -> statement.executeUpdate("UPDATE orders SET price=0"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("read-only");
        }
    }

    private void catchUp(DirectoryMySqlNode target, DirectoryMySqlNode primary) {
        target.admin.execute("START REPLICA");
        target.awaitExecuted(primary.string("SELECT @@GLOBAL.gtid_executed"));
        target.admin.execute("STOP REPLICA");
    }

    private void unlogged(DirectoryMySqlNode server, String change, int expectedRows) throws Exception {
        try (Connection connection = server.admin.getDataSource().getConnection();
                var statement = connection.createStatement()) {
            statement.execute("SET GLOBAL read_only=OFF");
            try {
                statement.execute("SET SESSION sql_log_bin=0");
                assertThat(statement.executeUpdate(change)).isEqualTo(expectedRows);
            } finally {
                statement.execute(FREEZE);
            }
        }
    }
}
