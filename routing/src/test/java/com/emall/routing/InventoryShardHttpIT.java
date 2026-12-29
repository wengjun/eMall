package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.emall.testsupport.RedisContractCache;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

@EnabledIfSystemProperty(named = "emall.inventory.rpc-jar", matches = ".+")
@EnabledIf(KafkaContractBroker.CONDITION)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "spring.datasource.url=jdbc:h2:mem:stock_routes;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.flyway.enabled=true",
        "emall.routing.witness.url=jdbc:h2:mem:stock_heads;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "emall.routing.witness.username=sa", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
        "emall.internal.operations-token=stock-test", "emall.routing.virtual-shard-migration.virtual-shard-count=64"})
class InventoryShardHttpIT {
    private static final String TOPIC = "stock-release-drill";
    private static final int TABLES = 8;
    private static final int FIRST = 4096;
    private static final int PROBE = FIRST + TABLES * 2 + 5;
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> work);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final ObjectMapper json = new ObjectMapper();

    @BeforeAll
    static void schema() {
        var db = MYSQL.dataSource();
        Flyway.configure().dataSource(db).locations("filesystem:../inventory/src/main/resources/db/migration").load()
                .migrate();
        var sql = new JdbcTemplate(db);
        var rules = new HashMap<String, ShardBaseLayout.Table>();
        for (String table : List.of("inventory_item", "inventory_bucket", "inventory_reservation")) {
            rules.put(table, new ShardBaseLayout.Table(table, TABLES));
            for (int i = 0; i < TABLES; i++) {
                sql.execute("CREATE TABLE " + physical(table, i) + " LIKE " + table);
            }
        }
        var layout = new ShardBaseLayout(64, ShardRoutingProperties.KeyHash.MODULO_V1, "emall_inventory", 1,
                "default-region", "cell-a", Map.of(), rules);
        WitnessFixture.initialize("jdbc:h2:mem:stock_heads;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", layout,
                "inventory");
    }

    private static String physical(String table, int key) {
        return String.format(Locale.ROOT, "%s_%02d", table, key % TABLES);
    }

    @Test
    void stockReadsStayOnOneTableWhileTheRemainingWorkerTakesOver(@LocalServerPort int port) throws Exception {
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(20, TimeUnit.SECONDS);
            }
            try (var first = node("stock-a", port, broker); var second = node("stock-b", port, broker)) {
                first.awaitReady(http);
                second.awaitReady(http);
                var stock = new JdbcTemplate(MYSQL.dataSource());
                seed(stock, first, second);
                checkFanout(first, second);
                awaitPublication(stock, TABLES);
                expire(stock, first, second);
            }
            verifyEvents(broker);
        });
    }

    private PackagedTradeService node(String name, int port, String broker) throws Exception {
        return new PackagedTradeService(Path.of(System.getProperty("emall.inventory.rpc-jar")), name, work,
                MYSQL.dataSource(), broker, REDIS, "--emall.sharding.enabled=true",
                "--emall.sharding.database-shard-count=1", "--emall.sharding.virtual-shard-count=64",
                "--emall.internal.operations-token=stock-test",
                "--emall.sharding.route-directory.endpoint=http://127.0.0.1:" + port, "--emall.id.lease-enabled=true",
                "--emall.sharding.route-directory.http.point-timeout=5s",
                "--emall.sharding.route-directory.http.maintenance-timeout=6s", "--emall.events.topic=" + TOPIC,
                "--EMALL_TABLE_SHARD_COUNT=" + TABLES, "--emall.jobs.reservation-expiration.max-partitions-per-run=1");
    }

    private void seed(JdbcTemplate db, PackagedTradeService first, PackagedTradeService second) throws Exception {
        for (int i = 0; i <= TABLES; i++) {
            int sku = i == TABLES ? PROBE : FIRST + i;
            db.update("INSERT INTO " + physical("inventory_item", sku)
                    + " (sku_id,total,reserved,sold,updated_at) VALUES (?,10,0,0,UTC_TIMESTAMP(6))", sku);
            if (sku != PROBE) {
                var body = json.writeValueAsString(Map.of("requestId", "hold-" + i, "skuId", sku, "quantity", 3));
                var a = send(first, "reservations", body);
                var b = send(second, "reservations", body);
                assertThat(a.required("status").asText()).isEqualTo("RESERVED");
                assertThat(b.required("status").asText()).isEqualTo("RESERVED");
                assertThat(
                        db.queryForObject("SELECT reserved FROM " + physical("inventory_item", sku) + " WHERE sku_id=?",
                                Integer.class, sku))
                        .isEqualTo(3);
            }
        }
    }

    private void checkFanout(PackagedTradeService first, PackagedTradeService second) throws Exception {
        var mysql = MYSQL.dataSource();
        try (var root = mysql.getConnection("root", mysql.getPassword())) {
            var stats = new JdbcTemplate(new SingleConnectionDataSource(root, true));
            var before = fetches(stats);
            read(first);
            read(second);
            var after = fetches(stats);
            for (int i = 0; i < TABLES; i++) {
                var table = physical("inventory_item", i);
                assertThat(before).containsKey(table);
                assertThat(after).containsKey(table);
                long delta = after.get(table) - before.get(table);
                if (i == PROBE % TABLES) {
                    assertThat(delta).as("Probe table reads").isGreaterThanOrEqualTo(2L);
                } else {
                    assertThat(delta).as("Unexpected fanout to %s", table).isZero();
                }
            }
        }
    }

    private Map<String, Long> fetches(JdbcTemplate db) {
        Map<String, Long> result = new HashMap<>();
        db.query("SELECT OBJECT_NAME, COUNT_READ FROM performance_schema.table_io_waits_summary_by_table "
                + "WHERE OBJECT_SCHEMA=DATABASE()", rs -> {
                    result.put(rs.getString(1), rs.getLong(2));
                });
        return result;
    }

    private void expire(JdbcTemplate db, PackagedTradeService first, PackagedTradeService second) throws Exception {
        for (int i = 0; i < TABLES; i++) {
            assertThat(db.update("UPDATE " + physical("inventory_reservation", i)
                    + " SET expires_at=UTC_TIMESTAMP(6)-INTERVAL 1 DAY WHERE status='RESERVED'")).isOne();
        }
        var timings = new ArrayList<Long>();
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(80);
        int released = 0;
        int leftAtExit = 0;
        int readsAfterExit = 0;
        do {
            long start = System.nanoTime();
            read(leftAtExit == 0 && timings.size() % 2 == 0 ? first : second);
            timings.add(System.nanoTime() - start);
            if (leftAtExit > 0) {
                readsAfterExit++;
            }
            released = db.queryForObject("SELECT COUNT(*) FROM inventory_stock_ledger WHERE operation='STOCK_RELEASED'",
                    Integer.class);
            if (leftAtExit == 0 && released > 0 && released < TABLES) {
                // Stop between batches, not in the broker acknowledgment window.
                awaitPublication(db, TABLES + released);
                first.close();
                leftAtExit = TABLES - db.queryForObject(
                        "SELECT COUNT(*) FROM inventory_stock_ledger WHERE operation='STOCK_RELEASED'", Integer.class);
                assertThat(leftAtExit).isPositive();
            }
            Thread.sleep(100);
        } while (released < TABLES && System.nanoTime() < until);
        assertThat(readsAfterExit).as("Reads continued on the surviving worker").isPositive();
        assertThat(released).as("All reservations released").isEqualTo(TABLES);
        timings.sort(Long::compare);
        System.out.printf("SHARD_HTTP remaining=%d survivorReads=%d reads=%d p99Micros=%d%n", leftAtExit,
                readsAfterExit, timings.size(), timings.get((timings.size() * 99 - 1) / 100) / 1_000);
        for (int i = 0; i < TABLES; i++) {
            assertThat(db.queryForList("SELECT operation FROM inventory_stock_ledger WHERE request_id=? AND sku_id=?",
                    String.class, "hold-" + i, FIRST + i))
                    .containsExactlyInAnyOrder("STOCK_RESERVED", "STOCK_RELEASED");
            assertThat(db.queryForObject("SELECT reserved FROM " + physical("inventory_item", i) + " WHERE sku_id=?",
                    Integer.class, FIRST + i)).isZero();
            assertThat(db.queryForObject(
                    "SELECT status FROM " + physical("inventory_reservation", i) + " WHERE request_id=?", String.class,
                    "hold-" + i)).isEqualTo("RELEASED");
        }
        awaitPublication(db, TABLES * 2);
    }

    private void awaitPublication(JdbcTemplate db, int minimum) {
        Awaitility.await().atMost(Duration.ofSeconds(30))
                .untilAsserted(() -> assertThat(
                        db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE status='PUBLISHED'", Integer.class))
                        .isGreaterThanOrEqualTo(minimum));
    }

    private void read(PackagedTradeService node) throws Exception {
        var data = send(node, Integer.toString(PROBE), null);
        assertThat(data.required("skuId").asLong()).isEqualTo(PROBE);
        assertThat(data.required("total").asInt()).isEqualTo(10);
    }

    private JsonNode send(PackagedTradeService node, String path, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.address() + "/api/inventory/" + path))
                .timeout(Duration.ofSeconds(10));
        if (body != null) {
            request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body));
        }
        var response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).withFailMessage(() -> response.body()).isBetween(200, 299);
        return json.readTree(response.body()).required("data");
    }

    private void verifyEvents(String broker) throws Exception {
        var partition = new TopicPartition(TOPIC, 0);
        try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", broker, "enable.auto.commit", false),
                new StringDeserializer(), new StringDeserializer())) {
            consumer.assign(List.of(partition));
            consumer.seek(partition, 0);
            long end = consumer.endOffsets(List.of(partition), Duration.ofSeconds(10)).get(partition);
            assertThat(end).isEqualTo(TABLES * 2L);
            var receipts = new HashSet<String>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (consumer.position(partition) < end && System.nanoTime() < deadline) {
                for (var record : consumer.poll(Duration.ofMillis(250))) {
                    var event = json.readTree(record.value());
                    assertThat(receipts.add(record.key() + ":" + event.required("eventType").asText())).isTrue();
                }
            }
            for (int i = 0; i < TABLES; i++) {
                assertThat(receipts).contains("hold-" + i + ":inventory.reserved", "hold-" + i + ":inventory.released");
            }
        }
    }
}
