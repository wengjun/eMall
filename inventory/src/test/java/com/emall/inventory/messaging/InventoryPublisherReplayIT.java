package com.emall.inventory.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventTypes;
import com.emall.common.event.InventoryReservationEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfSystemProperty(named = "emall.inventory.publisher-previous-jar", matches = ".+")
class InventoryPublisherReplayIT {
    private static final int SKU = 10001;
    private static final String TOPIC = "stock-transitions";
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
    private static final TopicPartition DLT = new TopicPartition(TOPIC + ".dlt", 0);
    private static final Map<String, Integer> QUANTITIES =
            Map.of("sale-a", 2, "release-b", 3, "release-c", 4, "sale-d", 5);
    @TempDir
    static Path work;
    @TempDir
    static Path reporting;
    @RegisterExtension
    static final MySqlContractDatabase STOCK = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final MySqlContractDatabase METRICS = new MySqlContractDatabase(() -> reporting, false);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void priorAndCurrentPublishersDrainEachOthersBacklogAndReportingCanReplayTheResult() throws Exception {
        var old = Path.of(System.getProperty("emall.inventory.publisher-previous-jar"));
        var current = Path.of("target/inventory-0.1.0-SNAPSHOT.jar");
        assertThat(System.getProperty("emall.analytics.previous-jar")).as("actual archived reporting consumer")
                .isNotBlank();
        var analytics = Path.of(System.getProperty("emall.analytics.previous-jar"));
        String publisher = "com.emall.common.outbox.OutboxPublisherSupport";
        assertThat(PackagedTradeService.commonBytecode(old, publisher))
                .isNotEqualTo(PackagedTradeService.commonBytecode(current, publisher));
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", broker));
                    var blackhole = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1), new NewTopic(DLT.topic(), 1, (short) 1)))
                        .all().get(15, TimeUnit.SECONDS);
                String offline = "127.0.0.1:" + blackhole.getLocalPort();
                roundTrip(old, current, broker, offline);
                verifyEvents(broker);
                consume(analytics, "first-read", broker);
                consume(analytics, "cold-replay", broker);
            }
        });
    }

    private void roundTrip(Path old, Path current, String broker, String offline) throws Exception {
        var db = new JdbcTemplate(STOCK.dataSource());
        try (var original = inventory(old, "old-offline", broker, offline)) {
            original.awaitReady(http);
            reserve(original, "sale-a");
            reserve(original, "release-b");
            checkBacklog(db, original, 0);
            assertThat(end(broker)).isZero();
        }
        long cutoff;
        try (var upgraded = inventory(current, "new-online", broker, broker)) {
            upgraded.awaitReady(http);
            published(db, upgraded, 2);
            finish(upgraded, "sale-a", true);
            finish(upgraded, "release-b", false);
            post(upgraded, "/" + SKU + "/buckets", Map.of("bucketCount", 4));
            reserve(upgraded, "release-c");
            published(db, upgraded, 5);
            cutoff = end(broker);
            assertThat(cutoff).isGreaterThanOrEqualTo(5);
        }
        try (var isolated = inventory(current, "new-offline", broker, offline)) {
            isolated.awaitReady(http);
            finish(isolated, "release-c", false);
            reserve(isolated, "sale-d");
            checkBacklog(db, isolated, 5);
            assertThat(end(broker)).isEqualTo(cutoff);
        }
        try (var rollback = inventory(old, "old-online", broker, broker)) {
            rollback.awaitReady(http);
            published(db, rollback, 7);
            finish(rollback, "sale-d", true);
            finish(rollback, "sale-d", true);
            finish(rollback, "release-c", false);
            published(db, rollback, 8);
            var req = HttpRequest.newBuilder(URI.create(rollback.address() + "/api/inventory/" + SKU))
                    .timeout(Duration.ofSeconds(10)).GET().build();
            var item = data(http.send(req, HttpResponse.BodyHandlers.ofString()));
            assertThat(item.required("reserved").longValue()).isZero();
            assertThat(item.required("sold").longValue()).isEqualTo(7);
            assertThat(item.required("total").longValue()).isEqualTo(1000000);
        }
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isEqualTo(8);
        for (var entry : QUANTITIES.entrySet()) {
            String request = entry.getKey();
            String transition = request.startsWith("sale") ? "STOCK_CONFIRMED" : "STOCK_RELEASED";
            assertThat(db.queryForList("SELECT operation FROM inventory_stock_ledger WHERE request_id=? AND sku_id=?",
                    String.class, request, SKU)).containsExactlyInAnyOrder("STOCK_RESERVED", transition);
        }
    }

    private PackagedTradeService inventory(Path jar, String name, String broker, String producer) throws Exception {
        return new PackagedTradeService(jar, name, work, STOCK.dataSource(), broker, "--spring.flyway.enabled=true",
                "--emall.id.worker-id=91", "--emall.events.topic=" + TOPIC,
                "--spring.kafka.producer.bootstrap-servers=" + producer,
                "--spring.kafka.producer.properties.max.block.ms=1800");
    }

    private void checkBacklog(JdbcTemplate db, PackagedTradeService node, int completed) throws Exception {
        await(node, "two unacknowledged sends",
                () -> db.queryForObject(
                        "SELECT COUNT(*) FROM outbox_event WHERE retry_count>0 AND status IN ('FAILED','PROCESSING')",
                        Integer.class) == 2);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE status='PUBLISHED'", Integer.class))
                .isEqualTo(completed);
    }

    private void published(JdbcTemplate db, PackagedTradeService node, int count) throws Exception {
        await(node, "publisher receipts: " + count, () -> db
                .queryForObject("SELECT COUNT(*) FROM outbox_event WHERE status='PUBLISHED'", Integer.class) == count);
    }

    private void reserve(PackagedTradeService node, String request) throws Exception {
        assertThat(post(node, "/reservations",
                Map.of("requestId", request, "skuId", SKU, "quantity", QUANTITIES.get(request))).required("status")
                .asText()).isEqualTo("RESERVED");
    }

    private void finish(PackagedTradeService node, String request, boolean sold) throws Exception {
        var result = post(node, "/reservations/" + request + (sold ? "/confirm" : "/release"), Map.of());
        assertThat(result.required("status").asText()).isEqualTo(sold ? "CONFIRMED" : "RELEASED");
    }

    private JsonNode post(PackagedTradeService node, String path, Object body) throws Exception {
        var req = HttpRequest.newBuilder(URI.create(node.address() + "/api/inventory" + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return data(http.send(req, HttpResponse.BodyHandlers.ofString()));
    }

    private JsonNode data(HttpResponse<String> response) throws Exception {
        assertThat(response.statusCode()).as(response.body()).isBetween(200, 299);
        var body = json.readTree(response.body());
        assertThat(body.required("success").asBoolean()).as(response.body()).isTrue();
        return body.required("data");
    }

    private void verifyEvents(String broker) throws Exception {
        var db = new JdbcTemplate(STOCK.dataSource());
        Map<String, Long> versions = new HashMap<>();
        Set<String> events = new HashSet<>();
        try (var reader = reader(broker, "wire-check")) {
            reader.assign(List.of(PARTITION));
            reader.seek(PARTITION, 0);
            long end = reader.endOffsets(List.of(PARTITION)).get(PARTITION);
            long until = System.nanoTime() + Duration.ofSeconds(40).toNanos();
            while (reader.position(PARTITION) < end && System.nanoTime() < until) {
                for (var record : reader.poll(Duration.ofMillis(250))) {
                    var event = json.readValue(record.value(), OutboxEvent.class);
                    EventContractRegistry.validate(event);
                    var payload = InventoryReservationEventPayload.from(event);
                    String request = record.key();
                    assertThat(QUANTITIES).containsKey(request);
                    assertThat(event.aggregateType()).isEqualTo("InventoryReservation");
                    assertThat(event.aggregateId()).isEqualTo(request);
                    assertThat(payload.requestId()).isEqualTo(request);
                    assertThat(payload.skuId()).isEqualTo(SKU);
                    assertThat(payload.quantity()).isEqualTo(QUANTITIES.get(request));
                    var bucket = db.queryForObject("SELECT bucket_no FROM inventory_reservation WHERE request_id=?",
                            Integer.class, request);
                    assertThat(payload.bucketNo()).isEqualTo(bucket);
                    assertThat(event.aggregateVersion()).isIn(1L, 2L);
                    String terminal =
                            request.startsWith("sale") ? EventTypes.INVENTORY_CONFIRMED : EventTypes.INVENTORY_RELEASED;
                    String type = event.aggregateVersion() == 1 ? EventTypes.INVENTORY_RESERVED : terminal;
                    assertThat(event.eventType()).isEqualTo(type);
                    assertThat(payload.status())
                            .isEqualTo(type.substring(type.indexOf('.') + 1).toUpperCase(java.util.Locale.ROOT));
                    assertThat(db.queryForObject(
                            "SELECT event_id FROM outbox_event WHERE aggregate_id=? AND aggregate_version=?",
                            String.class, request, event.aggregateVersion())).isEqualTo(event.eventId());
                    if (events.add(event.eventId())) {
                        assertThat(event.aggregateVersion()).isEqualTo(versions.getOrDefault(request, 0L) + 1);
                        versions.put(request, event.aggregateVersion());
                    }
                }
            }
            assertThat(reader.position(PARTITION)).isEqualTo(end);
        }
        assertThat(events).hasSize(8);
        assertThat(versions).hasSize(4).doesNotContainValue(1L);
    }

    private void consume(Path jar, String group, String broker) throws Exception {
        var partitions = Set.of(PARTITION);
        try (var offsets = reader(broker, group)) {
            offsets.assign(partitions);
            offsets.commitSync(Map.of(PARTITION, new OffsetAndMetadata(0)));
            assertThat(offsets.committed(partitions).get(PARTITION).offset()).isZero();
            long end = offsets.endOffsets(partitions).get(PARTITION);
            try (var report = new PackagedTradeService(jar, group, work, METRICS.dataSource(), broker,
                    "--spring.flyway.enabled=true", "--emall.olap.engine=mysql", "--emall.id.worker-id=92",
                    "--emall.events.inventory-topic=" + TOPIC, "--spring.kafka.consumer.group-id=" + group,
                    "--spring.kafka.consumer.auto-offset-reset=earliest")) {
                report.awaitReady(http);
                await(report, "inventory metrics checkpoint",
                        () -> offsets.committed(partitions).get(PARTITION).offset() == end);
                assertThat(offsets.endOffsets(Set.of(DLT)).get(DLT)).isZero();
                var metrics = new JdbcTemplate(METRICS.dataSource());
                for (String request : QUANTITIES.keySet()) {
                    String terminal =
                            request.startsWith("sale") ? EventTypes.INVENTORY_CONFIRMED : EventTypes.INVENTORY_RELEASED;
                    assertThat(metrics.queryForList(
                            "SELECT metric_name FROM metric_point WHERE dimension_key=? AND metric_value=1",
                            String.class, "InventoryReservation:" + request)).containsExactlyInAnyOrder(
                                    "core.event." + EventTypes.INVENTORY_RESERVED, "core.event." + terminal);
                }
                assertThat(metrics.queryForObject("SELECT COUNT(*) FROM metric_point", Integer.class)).isEqualTo(8);
                var stock = new JdbcTemplate(STOCK.dataSource());
                assertThat(metrics.queryForList("SELECT message_id FROM processed_message WHERE status='PROCESSED'",
                        String.class)).containsExactlyInAnyOrderElementsOf(
                                stock.queryForList("SELECT event_id FROM outbox_event", String.class));
                assertThat(
                        metrics.queryForList(
                                "SELECT aggregate_id FROM consumed_aggregate_version "
                                        + "WHERE consumer_name='analytics-core-event-consumer' "
                                        + "AND aggregate_type='InventoryReservation' AND aggregate_version=2",
                                String.class))
                        .containsExactlyInAnyOrderElementsOf(QUANTITIES.keySet());
            }
        }
    }

    private long end(String broker) {
        try (var reader = reader(broker, "end-observer")) {
            return reader.endOffsets(Set.of(PARTITION)).get(PARTITION);
        }
    }

    private KafkaConsumer<String, String> reader(String broker, String group) {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", broker, "group.id", group, "enable.auto.commit", false,
                "default.api.timeout.ms", 10000), new StringDeserializer(), new StringDeserializer());
    }

    private void await(PackagedTradeService node, String task, BooleanSupplier done) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (!done.getAsBoolean()) {
            node.requireLive();
            if (System.nanoTime() >= until) {
                throw new AssertionError(task + ": " + node.tail());
            }
            Thread.sleep(200);
        }
    }
}
