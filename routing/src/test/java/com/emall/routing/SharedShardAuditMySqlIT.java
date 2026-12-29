package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.datasource.url=jdbc:h2:mem:slice;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "spring.datasource.username=sa", "spring.datasource.password=", "spring.flyway.enabled=true",
                "spring.datasource.driver-class-name=org.h2.Driver", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
                "emall.routing.witness.url=jdbc:h2:mem:slice_heads;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "emall.routing.witness.username=sa", "emall.routing.switch-check.segment-rows=1",
                "emall.routing.switch-check.max-rows=12", "emall.routing.virtual-shard-migration.virtual-shard-count=4",
                "emall.routing.virtual-shard-migration.minimum-cutover-delay=100ms",
                "emall.routing.virtual-shard-migration.mapping-cache-ttl=50ms",
                "emall.internal.operations-token=slice-test"})
class SharedShardAuditMySqlIT {
    private static final ShardBaseLayout LAYOUT =
            new ShardBaseLayout(4, ShardRoutingProperties.KeyHash.MODULO_V1, "source", 1, "region", "cell", Map.of(),
                    Map.of("order_record", new ShardBaseLayout.Table("orders", 1), "order_create_saga",
                            new ShardBaseLayout.Table("saga", 1), "order_payment_confirmation",
                            new ShardBaseLayout.Table("confirmation", 1), "outbox_event",
                            new ShardBaseLayout.Table("events", 1)));
    private static final PhysicalShardPlacement TARGET =
            new PhysicalShardPlacement("dest", 1, "region", "other", LAYOUT.placement(1).physicalTables());
    @TempDir
    static Path sourceWork;
    @TempDir
    static Path targetWork;
    @RegisterExtension
    static final MySqlContractDatabase SOURCE = new MySqlContractDatabase(() -> sourceWork, false);
    @RegisterExtension
    static final MySqlContractDatabase DEST = new MySqlContractDatabase(() -> targetWork, false);
    @Autowired
    private VirtualShardMigrationService service;

    @BeforeAll
    static void init() {
        WitnessFixture.initialize("jdbc:h2:mem:slice_heads;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", LAYOUT, "order");
        for (var database : new MySqlContractDatabase[]{SOURCE, DEST}) {
            var sql = new JdbcTemplate(database.dataSource());
            sql.execute("CREATE TABLE orders(order_id BIGINT PRIMARY KEY,user_id BIGINT,shard_id INT,note TEXT)");
            sql.execute("CREATE TABLE saga(id BIGINT PRIMARY KEY,user_id BIGINT)");
            sql.execute("CREATE TABLE confirmation(order_id BIGINT PRIMARY KEY,amount INT)");
            sql.execute("CREATE TABLE events(id BIGINT PRIMARY KEY,aggregate_type VARCHAR(30),payload TEXT,"
                    + "status VARCHAR(32) DEFAULT 'NEW',claimed_until TIMESTAMP(6) NULL)");
            sql.execute("CREATE TABLE processed_message(message_id VARCHAR(128) PRIMARY KEY,shard_owner BIGINT)");
            sql.execute("CREATE TABLE consumed_aggregate_version(consumer_aggregate_id VARCHAR(320) PRIMARY KEY,"
                    + "shard_owner BIGINT)");
            sql.execute("CREATE TABLE order_route_index(order_id BIGINT PRIMARY KEY,user_id BIGINT)");
            sql.execute("CREATE TABLE order_record_archive LIKE orders");
            sql.execute("CREATE TABLE outbox_event_archive LIKE events");
            sql.execute("CREATE TABLE idempotency_record(id BIGINT PRIMARY KEY,business_id VARCHAR(128),"
                    + "business_type VARCHAR(64),status VARCHAR(32))");
            sql.execute("CREATE TABLE idempotency_record_archive LIKE idempotency_record");
            sql.execute("CREATE TABLE outbox_aggregate_sequence(aggregate_key VARCHAR(256) PRIMARY KEY,"
                    + "aggregate_version BIGINT)");
        }
    }

    @BeforeEach
    void resetOrderData() {
        for (var database : new MySqlContractDatabase[]{SOURCE, DEST}) {
            var sql = new JdbcTemplate(database.dataSource());
            for (var table : List.of("events", "confirmation", "saga", "orders", "outbox_aggregate_sequence",
                    "order_route_index", "idempotency_record")) {
                sql.update("DELETE FROM " + table);
            }
            sql.update("INSERT INTO orders VALUES (20,5,0,'owned'),(21,6,1,'other')");
            sql.update("INSERT INTO order_route_index VALUES (20,5)");
            sql.update("INSERT INTO outbox_aggregate_sequence VALUES ('Order:20',1)");
            sql.update("INSERT INTO idempotency_record VALUES (1,'5','Order','PROCESSING')");
            sql.update("INSERT INTO saga VALUES (2,5),(3,6)");
            sql.update("INSERT INTO confirmation VALUES (20,200),(21,300)");
            sql.update("INSERT INTO events(id,aggregate_type,payload) VALUES (1,'Order',JSON_OBJECT('userId',5)),"
                    + "(2,'Order',JSON_OBJECT('userId',6))");
        }
    }

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry registry) {
        endpoint(registry, 0, SOURCE, LAYOUT.placement(1));
        endpoint(registry, 1, DEST, TARGET);
    }

    private static void endpoint(DynamicPropertyRegistry registry, int index, MySqlContractDatabase db,
            PhysicalShardPlacement placement) {
        String prefix = "emall.routing.switch-check.endpoints[" + index + "].";
        registry.add(prefix + "namespace", () -> "order");
        registry.add(prefix + "virtual-shard", () -> 1);
        registry.add(prefix + "placement.database-name", placement::databaseName);
        registry.add(prefix + "placement.database-index", placement::databaseIndex);
        registry.add(prefix + "placement.region-id", placement::regionId);
        registry.add(prefix + "placement.cell-id", placement::cellId);
        placement.physicalTables().forEach(
                (name, table) -> registry.add(prefix + "placement.physical-tables[" + name + "]", () -> table));
        registry.add(prefix + "server-uuid",
                () -> new JdbcTemplate(db.dataSource()).queryForObject("SELECT @@server_uuid", String.class));
        registry.add(prefix + "host", () -> "127.0.0.1");
        registry.add(prefix + "port", () -> java.net.URI.create(db.dataSource().getUrl().substring(5)).getPort());
        registry.add(prefix + "schema",
                () -> new JdbcTemplate(db.dataSource()).queryForObject("SELECT DATABASE()", String.class));
        registry.add(prefix + "username", () -> db.dataSource().getUsername());
        registry.add(prefix + "password", () -> db.dataSource().getPassword());
    }

    @Test
    void resolvesProductEventsByTheirAggregateInsteadOfTheEventId() throws Exception {
        var sql = new JdbcTemplate(SOURCE.dataSource());
        sql.execute("CREATE TABLE product(sku_id BIGINT PRIMARY KEY)");
        sql.execute("CREATE TABLE outbox_event(event_id BIGINT PRIMARY KEY,aggregate_type TEXT,aggregate_id TEXT)");
        sql.update("INSERT INTO product VALUES(9007199254740993),(6)");
        sql.update("INSERT INTO outbox_event VALUES(1,'Product','6'),(2,'Product','9007199254740993')");
        var snapshot = slice("product", "product", "outbox_event");
        sql.update("DELETE FROM outbox_event WHERE event_id=1");
        assertThat(slice("product", "product", "outbox_event").routedTables()).isEqualTo(snapshot.routedTables());
        sql.update("UPDATE outbox_event SET aggregate_type='Unknown'");
        assertThatThrownBy(() -> slice("product", "product", "outbox_event")).hasMessageContaining("business owner");
    }

    @Test
    void resolvesInventoryReservationsAndBucketsBySku() throws Exception {
        var sql = new JdbcTemplate(SOURCE.dataSource());
        var names = List.of("inventory_item", "inventory_bucket", "inventory_reservation");
        for (var name : names) {
            sql.execute("CREATE TABLE " + name + "(id BIGINT PRIMARY KEY, sku_id BIGINT NOT NULL)");
            sql.update("INSERT INTO " + name + " VALUES(1,6),(2,9),(5,10)");
        }
        var snapshot = slice("inventory", names.toArray(String[]::new));
        assertThat(snapshot.scannedRows()).isEqualTo(9);
        assertThat(snapshot.routedTables()).hasSize(3).allSatisfy((key, value) -> assertThat(value.rows()).isOne());
    }

    @Test
    void resolvesPaymentRecordsByOrderIncludingTablesWithoutAnOrderColumn() throws Exception {
        var sql = new JdbcTemplate(SOURCE.dataSource());
        for (var name : List.of("payment_order", "payment_ledger_entry")) {
            sql.execute("CREATE TABLE " + name + "(payment_id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL)");
            sql.update("INSERT INTO " + name + " VALUES(1,6),(2,9),(5,10)");
        }
        for (var name : List.of("payment_channel_statement", "payment_reconciliation_record")) {
            sql.execute("CREATE TABLE " + name + "(id BIGINT PRIMARY KEY, payment_id BIGINT NOT NULL)");
            sql.update("INSERT INTO " + name + " VALUES(1,1),(2,2),(5,5)");
        }
        var snapshot = slice("payment", "payment_order", "payment_ledger_entry", "payment_channel_statement",
                "payment_reconciliation_record");
        assertThat(snapshot.scannedRows()).isEqualTo(12);
        assertThat(snapshot.routedTables()).hasSize(4).allSatisfy((key, value) -> assertThat(value.rows()).isOne());
    }

    private ShardSliceAudit.Snapshot slice(String namespace, String... tables) throws Exception {
        var rules = new HashMap<String, ShardBaseLayout.Table>();
        for (var name : tables) {
            rules.put(name, new ShardBaseLayout.Table(name, 1));
        }
        var layout = new ShardBaseLayout(4, ShardRoutingProperties.KeyHash.MODULO_V1, "src", 1, "region", "cell",
                Map.of(), rules);
        var destination =
                new PhysicalShardPlacement("dest", 1, "region", "other", layout.placement(1).physicalTables());
        var placement = new VirtualShardPlacement(namespace, 1, 2, 1, ShardMigrationState.PREPARING,
                layout.placement(1), destination, null, Instant.EPOCH, "test");
        try (var connection = SOURCE.dataSource().getConnection()) {
            return MySqlShardDigest.slice(connection, placement, layout, placement.primary(), 12, 1,
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10));
        }
    }

    private VirtualShardPlacement startOrderMove() {
        long version = service.resolve("order", 1).map(VirtualShardPlacement::mappingVersion).orElse(1L);
        return service.start("order", 1, LAYOUT.placement(1), TARGET, version, "ops");
    }

    @Test
    void freezesOnlyAfterDrainAndRemovesOnlyAfterRollbackWithoutAuthorizingSharedCutover() throws Exception {
        var planned = startOrderMove();
        var source = new JdbcTemplate(SOURCE.dataSource());
        var id = planned.migrationId();
        var target = new JdbcTemplate(DEST.dataSource());
        target.update("DELETE FROM confirmation WHERE order_id=20");
        target.update("DELETE FROM orders WHERE order_id=20");
        target.update("DELETE FROM events WHERE id=1");
        target.update("DELETE FROM saga WHERE id=2");
        target.update("DELETE FROM outbox_aggregate_sequence");
        target.update("DELETE FROM idempotency_record");
        target.update("DELETE FROM order_route_index");
        allowTestTriggers(SOURCE,
                () -> assertThat(
                        service.sourceFence(SharedShardFence.Action.INSTALL, "order", 1, planned.mappingVersion(), id))
                        .isEqualTo("CAPTURING"));
        allowTestTriggers(DEST,
                () -> assertThat(service
                        .copyShard(SharedShardCopy.Action.PREPARE, "order", 1, planned.mappingVersion(), id).status())
                        .isEqualTo("FROZEN"));
        assertThatThrownBy(
                () -> service.copyShard(SharedShardCopy.Action.BASELINE, "order", 1, planned.mappingVersion(), id))
                .hasMessageContaining("phase");
        assertThatThrownBy(() -> target.update("INSERT INTO orders VALUES(20,5,1,'unexpected')"))
                .hasMessageContaining("fenced");
        assertThat(target.update("UPDATE orders SET note='neighbor' WHERE order_id=21")).isOne();
        var copying = service.advance("order", 1, planned.mappingVersion(), ShardMigrationState.COPYING, null, "ops");
        assertThat(service.copyShard(SharedShardCopy.Action.BASELINE, "order", 1, copying.mappingVersion(), id).rows())
                .isEqualTo(7);
        assertThat(
                service.copyShard(SharedShardCopy.Action.BASELINE, "order", 1, copying.mappingVersion(), id).status())
                .isEqualTo("BASELINE_ALREADY_COMMITTED");
        assertThat(service.auditSlice("order", 1, copying.mappingVersion()).isSameRoutedData()).isTrue();
        source.update("UPDATE confirmation SET amount=201 WHERE order_id=20");
        source.update("UPDATE idempotency_record SET status='SUCCEEDED' WHERE id=1");
        source.update("UPDATE outbox_aggregate_sequence SET aggregate_version=2");
        assertThatThrownBy(() -> source.update("DELETE FROM order_route_index WHERE order_id=20"))
                .hasMessageContaining("orphan");
        source.update("DELETE FROM saga WHERE id=2");
        assertThat(service.auditSlice("order", 1, copying.mappingVersion()).isSameRoutedData()).isFalse();
        var claimed = new VirtualShardMigrationEvidence("claimed", 7L, 7L, "same", "same", 0L, null);
        var catchUp =
                service.advance("order", 1, copying.mappingVersion(), ShardMigrationState.CATCHING_UP, claimed, "ops");
        assertThat(service.copyShard(SharedShardCopy.Action.REPLAY, "order", 1, catchUp.mappingVersion(), id).rows())
                .isEqualTo(6);
        assertThat(target.queryForObject("SELECT status FROM idempotency_record", String.class)).isEqualTo("SUCCEEDED");
        assertThat(target.queryForObject("SELECT aggregate_version FROM outbox_aggregate_sequence", Long.class))
                .isEqualTo(2);
        assertThat(target.queryForObject("SELECT amount FROM confirmation WHERE order_id=20", Integer.class))
                .isEqualTo(201);
        assertThat(target.queryForObject("SELECT COUNT(*) FROM saga WHERE id=2", Integer.class)).isZero();
        assertThat(service.auditSlice("order", 1, catchUp.mappingVersion()).isSameRoutedData()).isTrue();
        source.update("UPDATE orders SET note='late' WHERE order_id=20");
        long version = catchUp.mappingVersion();
        for (var phase : List.of(ShardMigrationState.VERIFYING, ShardMigrationState.CUTOVER_PENDING)) {
            version = service.advance("order", 1, version, phase, claimed, "ops").mappingVersion();
        }
        long frozenVersion = version;
        var deadline = service.resolve("order", 1).orElseThrow().cutoverNotBefore();
        Awaitility.await().atMost(Duration.ofSeconds(3)).until(() -> Instant.now().isAfter(deadline));
        assertThatThrownBy(() -> service.copyShard(SharedShardCopy.Action.REPLAY, "order", 1, frozenVersion, id))
                .hasMessageContaining("isolation");
        assertThat(service.sourceFence(SharedShardFence.Action.FREEZE, "order", 1, frozenVersion, id))
                .isEqualTo("FROZEN");
        assertThat(service.copyShard(SharedShardCopy.Action.REPLAY, "order", 1, frozenVersion, id).owners()).isOne();
        assertThat(service.auditSlice("order", 1, frozenVersion).isSameRoutedData()).isTrue();
        assertThatThrownBy(() -> source.update("UPDATE orders SET note='unexpected' WHERE order_id=20"))
                .hasMessageContaining("fenced");
        assertThatThrownBy(() -> service.collect("order", 1, frozenVersion)).hasMessageContaining("shared");
        var rollback = service.rollback("order", 1, frozenVersion, null, "ops");
        assertThatThrownBy(() -> source.update("UPDATE orders SET note='unexpected' WHERE order_id=20"))
                .hasMessageContaining("fenced");
        assertThat(service.copyShard(SharedShardCopy.Action.DISCARD, "order", 1, rollback.mappingVersion(), id).rows())
                .isEqualTo(6);
        assertThat(target.queryForList("SELECT note FROM orders", String.class)).containsExactly("neighbor");
        assertThat(service.sourceFence(SharedShardFence.Action.REMOVE, "order", 1, rollback.mappingVersion(), id))
                .isEqualTo("REMOVED");
        assertThat(source.update("UPDATE orders SET note='owned' WHERE order_id=20")).isOne();
    }

    private void allowTestTriggers(MySqlContractDatabase database, org.junit.jupiter.api.function.Executable task)
            throws Exception {
        var source = new JdbcTemplate(database.dataSource());
        try (var db = database.dataSource().getConnection("root", database.dataSource().getPassword());
                var sql = db.createStatement()) {
            // Only the disposable server needs to let the unprivileged test account define
            // triggers.
            boolean original = source.queryForObject("SELECT @@GLOBAL.log_bin_trust_function_creators", Boolean.class);
            sql.execute("SET GLOBAL log_bin_trust_function_creators=1");
            try {
                org.junit.jupiter.api.Assertions.assertDoesNotThrow(task);
            } finally {
                sql.execute("SET GLOBAL log_bin_trust_function_creators=" + (original ? 1 : 0));
            }
        }
    }

    @Test
    void comparesOnlyOwnedRowsWithoutGrantingACutover(@LocalServerPort int port) {
        var planned = startOrderMove();
        long version = planned.mappingVersion();
        assertThatThrownBy(() -> service.sourceFence(SharedShardFence.Action.INSTALL, "order", 1, version - 1,
                planned.migrationId())).hasMessageContaining("version");
        assertThatThrownBy(
                () -> service.sourceFence(SharedShardFence.Action.INSTALL, "order", 1, version, "different-migration"))
                .hasMessageContaining("original source");
        for (var action : List.of(SharedShardFence.Action.FREEZE, SharedShardFence.Action.REMOVE)) {
            assertThatThrownBy(() -> service.sourceFence(action, "order", 1, version, planned.migrationId()))
                    .hasMessageContaining("phase");
        }
        var target = new JdbcTemplate(DEST.dataSource());
        target.update("UPDATE orders SET note='not replicated' WHERE order_id=21");
        target.update("DELETE FROM events WHERE id=2");
        var response = RestClient.create("http://127.0.0.1:" + port).post()
                .uri("/internal/virtual-shards/order/1/audit-slice?expectedVersion=" + version)
                .header("X-Internal-Token", "slice-test").retrieve().body(JsonNode.class).required("data");
        assertThat(response.required("sameRoutedData").asBoolean()).isTrue();
        assertThat(response.has("fence")).isFalse();
        assertThat(response.path("source").required("scannedRows").asInt()).isEqualTo(11);
        assertThat(response.path("target").required("scannedRows").asInt()).isEqualTo(10);
        var initial = service.auditSlice("order", 1, version);
        assertThat(initial.source().routedTables()).hasSize(12).allSatisfy((logical, table) -> {
            boolean inbox = logical.equals("processed_message") || logical.equals("consumed_aggregate_version");
            assertThat(table.rows()).as(logical).isEqualTo(inbox || logical.endsWith("_archive") ? 0 : 1);
        });
        assertThatThrownBy(() -> service.collect("order", 1, version)).hasMessageContaining("frozen");
        assertThatThrownBy(() -> service.auditSlice("order", 1, 1)).hasMessageContaining("version");
        target.update("INSERT INTO processed_message VALUES ('historical',NULL)");
        assertThatThrownBy(() -> service.auditSlice("order", 1, version)).hasMessageContaining("business owner");
        target.update("DELETE FROM processed_message WHERE message_id='historical'");
        target.update("INSERT INTO consumed_aggregate_version VALUES ('historical',NULL)");
        assertThatThrownBy(() -> service.auditSlice("order", 1, version)).hasMessageContaining("business owner");
        target.update("DELETE FROM consumed_aggregate_version WHERE consumer_aggregate_id='historical'");
        target.update("UPDATE confirmation SET amount=201 WHERE order_id=20");
        var unequal = service.auditSlice("order", 1, version);
        assertThat(unequal.isSameRoutedData()).isFalse();
        assertThat(unequal.source().routedTables().get("order_payment_confirmation").checksum())
                .isNotEqualTo(unequal.target().routedTables().get("order_payment_confirmation").checksum());
        target.update("INSERT INTO confirmation VALUES(999,1)");
        assertThatThrownBy(() -> service.auditSlice("order", 1, version)).hasMessageContaining("business owner");
        target.update("DELETE FROM confirmation WHERE order_id=999");
        target.update("INSERT INTO saga VALUES (4,6),(5,6),(6,6),(7,6),(8,6),(9,6)");
        assertThatThrownBy(() -> service.auditSlice("order", 1, version)).hasMessageContaining("row budget");
        assertThat(service.resolve("order", 1)).contains(planned);
        service.rollback("order", 1, version, null, "ops");
    }
}
