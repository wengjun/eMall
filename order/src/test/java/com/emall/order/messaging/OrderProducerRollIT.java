package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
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

@EnabledIfSystemProperty(named = "emall.order.previous-jar", matches = ".+")
class OrderProducerRollIT {
    private static final String TOPIC = "order-publisher-roll";
    private static final long SKU = 10001;
    private static final BigDecimal TOTAL = new BigDecimal("7998.00");
    @TempDir
    static Path work;
    @TempDir
    static Path inventoryData;
    @TempDir
    static Path productData;
    @RegisterExtension
    static final MySqlContractDatabase ORDERS = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final MySqlContractDatabase STOCK = new MySqlContractDatabase(() -> inventoryData, false);
    @RegisterExtension
    static final MySqlContractDatabase CATALOG = new MySqlContractDatabase(() -> productData, false);
    private final ObjectMapper json =
            new ObjectMapper().findAndRegisterModules().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<String, OutboxEvent> observed = new HashMap<>();

    @Test
    void realOrderWritesRemainPublishableAfterUpgradeAndRollback() throws Exception {
        Path old = Path.of(System.getProperty("emall.order.previous-jar"));
        String previousInventory = System.getProperty("emall.inventory.previous-jar");
        assertThat(previousInventory).as("the pinned inventory artifact is required for replay").isNotBlank();
        Path current = artifact("order");
        String publisher = "com.emall.common.outbox.OutboxPublisherSupport";
        assertThat(Arrays.equals(PackagedTradeService.commonBytecode(old, publisher),
                PackagedTradeService.commonBytecode(current, publisher))).as("distinct producer code").isFalse();
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
                admin.createTopics(
                        List.of(new NewTopic(TOPIC, 1, (short) 1), new NewTopic(TOPIC + ".dlt", 1, (short) 1))).all()
                        .get(15, TimeUnit.SECONDS);
            }
            try (var product = new PackagedTradeService(artifact("product"), "catalog", work, CATALOG.dataSource(),
                    broker, "--spring.flyway.enabled=true", "--emall.id.worker-id=61");
                    var inventory = new PackagedTradeService(artifact("inventory"), "stock", work, STOCK.dataSource(),
                            broker, "--spring.flyway.enabled=true", "--emall.id.worker-id=62",
                            "--emall.events.order-topic=" + TOPIC);
                    var observer = new KafkaConsumer<String, String>(
                            Map.of("bootstrap.servers", broker, "enable.auto.commit", false), new StringDeserializer(),
                            new StringDeserializer())) {
                product.awaitReady(http);
                inventory.awaitReady(http);
                var partition = new TopicPartition(TOPIC, 0);
                observer.assign(List.of(partition));
                observer.seek(partition, 0);
                exercise(old, current, product.address(), inventory.address(), broker, observer);
                inventory.close();
                replayWithPreviousInventory(Path.of(previousInventory), broker, partition);
            }
        });
    }

    private void replayWithPreviousInventory(Path jar, String broker, TopicPartition partition) throws Exception {
        var stock = new JdbcTemplate(STOCK.dataSource());
        String ledger = "SELECT ledger_id,operation,reserved_delta,sold_delta FROM inventory_stock_ledger "
                + "WHERE sku_id=? ORDER BY ledger_id";
        var original = stock.queryForList(ledger, SKU);
        assertThat(original).isNotEmpty();
        String group = "inventory-history-replay";
        try (var offsets = new KafkaConsumer<String, String>(
                Map.of("bootstrap.servers", broker, "group.id", group, "enable.auto.commit", false),
                new StringDeserializer(), new StringDeserializer())) {
            offsets.assign(List.of(partition));
            var partitions = java.util.Set.of(partition);
            long end = offsets.endOffsets(partitions).get(partition);
            assertThat(end).isGreaterThanOrEqualTo(4);
            offsets.commitSync(Map.of(partition, new OffsetAndMetadata(0)));
            assertThat(offsets.committed(partitions).get(partition).offset()).isZero();
            try (var history = new PackagedTradeService(jar, "replay", work, STOCK.dataSource(), broker,
                    "--spring.flyway.enabled=true", "--emall.events.order-topic=" + TOPIC,
                    "--spring.kafka.consumer.group-id=" + group, "--spring.kafka.consumer.auto-offset-reset=none",
                    "--emall.id.worker-id=62")) {
                history.awaitReady(http);
                long until = System.nanoTime() + Duration.ofMinutes(1).toNanos();
                while (offsets.committed(partitions).get(partition).offset() < end && System.nanoTime() < until) {
                    history.requireLive();
                    Thread.sleep(100);
                }
                assertThat(offsets.committed(partitions).get(partition).offset()).as("historical replay checkpoint")
                        .isEqualTo(end);
                var dlt = new TopicPartition(TOPIC + ".dlt", 0);
                assertThat(offsets.endOffsets(List.of(dlt)).get(dlt)).isZero();
                assertThat(stock.queryForList(ledger, SKU)).isEqualTo(original);
                assertThat(stock.queryForMap("SELECT reserved,sold FROM inventory_item WHERE sku_id=?", SKU))
                        .containsEntry("reserved", 0L).containsEntry("sold", 2L);
                String cancel = observed.values().stream().filter(e -> EventTypes.ORDER_CANCELLED.equals(e.eventType()))
                        .findFirst().orElseThrow().eventId();
                assertThat(stock.queryForObject(
                        "SELECT COUNT(*) FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                        Integer.class, cancel)).isOne();
            }
        }
    }

    private void exercise(Path old, Path current, String catalog, String inventory, String broker,
            KafkaConsumer<String, String> kafka) throws Exception {
        var db = new JdbcTemplate(ORDERS.dataSource());
        try (var previous = order(old, "old", 63, catalog, inventory, broker)) {
            previous.awaitReady(http);
            long first = checkout(previous, "before-upgrade").required("orderId").longValue();
            expect(kafka, db, first, 1, EventTypes.ORDER_CREATED, "CREATED", "before-upgrade");
            try (var next = order(current, "new", 64, catalog, inventory, broker)) {
                next.awaitReady(http);
                assertThat(checkout(next, "before-upgrade").required("orderId").longValue()).isEqualTo(first);
                assertThat(post(next, "/api/orders/" + first + "/cancel", Map.of()).required("status").asText())
                        .isEqualTo("CANCELLED");
                var cancelled = expect(kafka, db, first, 2, EventTypes.ORDER_CANCELLED, "CANCELLED", "before-upgrade");
                var stock = new JdbcTemplate(STOCK.dataSource());
                awaitCount(stock, "SELECT COUNT(*) FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                        cancelled.eventId(), 1);
                assertThat(getStatus(previous, first)).isEqualTo("CANCELLED");
                previous.close();
                long second = checkout(next, "after-upgrade").required("orderId").longValue();
                assertThat(second).isNotEqualTo(first);
                expect(kafka, db, second, 1, EventTypes.ORDER_CREATED, "CREATED", "after-upgrade");
                try (var rollback = order(old, "rollback", 63, catalog, inventory, broker)) {
                    rollback.awaitReady(http);
                    assertThat(checkout(rollback, "after-upgrade").required("orderId").longValue()).isEqualTo(second);
                    var command = Map.of("paymentId", 75001, "paidAmount", TOTAL, "currency", "CNY", "channelTradeNo",
                            "roll-1");
                    String path = "/api/orders/" + second + "/confirm-payment";
                    assertThat(post(rollback, path, command).asBoolean()).isTrue();
                    expect(kafka, db, second, 2, EventTypes.ORDER_PAID, "PAID", "after-upgrade");
                    assertThat(getStatus(next, second)).isEqualTo("PAID");
                    next.close();
                    assertThat(post(rollback, path, command).asBoolean()).isTrue();
                }
            }
        }
        assertThat(db.queryForList("SELECT status FROM order_record ORDER BY order_id", String.class))
                .containsExactlyInAnyOrder("CANCELLED", "PAID");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isEqualTo(4);
        assertThat(observed).hasSize(4);
        var stock = new JdbcTemplate(STOCK.dataSource());
        assertThat(stock.queryForMap("SELECT reserved,sold FROM inventory_item WHERE sku_id=?", SKU))
                .containsEntry("reserved", 0L).containsEntry("sold", 2L);
    }

    private OutboxEvent expect(KafkaConsumer<String, String> kafka, JdbcTemplate db, long orderId, long version,
            String type, String status, String request) throws Exception {
        long until = System.nanoTime() + Duration.ofMinutes(1).toNanos();
        while (System.nanoTime() < until) {
            OutboxEvent matched = null;
            for (var record : kafka.poll(Duration.ofMillis(500))) {
                var event = json.readValue(record.value(), OutboxEvent.class);
                EventContractRegistry.validate(event);
                assertThat(record.key()).isEqualTo(event.aggregateId());
                var prior = observed.putIfAbsent(event.eventId(), event);
                if (prior != null) {
                    assertThat(event.payload()).isEqualTo(prior.payload());
                    assertThat(event.aggregateVersion()).isEqualTo(prior.aggregateVersion());
                    assertThat(event.aggregateId()).isEqualTo(prior.aggregateId());
                    assertThat(event.eventType()).isEqualTo(prior.eventType());
                    continue;
                }
                assertThat(matched).as("one durable event per business transition").isNull();
                assertThat(event.aggregateType()).isEqualTo("Order");
                assertThat(event.aggregateId()).isEqualTo(Long.toString(orderId));
                assertThat(event.aggregateVersion()).isEqualTo(version);
                assertThat(event.eventType()).isEqualTo(type);
                var payload = OrderEventPayload.from(event);
                assertThat(payload.orderId()).isEqualTo(orderId);
                assertThat(payload.status()).isEqualTo(status);
                assertThat(payload.skuId()).isEqualTo(SKU);
                assertThat(payload.userId()).isEqualTo(101);
                assertThat(payload.quantity()).isEqualTo(2);
                assertThat(payload.inventoryReservationId()).isEqualTo(request);
                assertThat(payload.payableAmount()).isEqualByComparingTo(TOTAL);
                matched = event;
            }
            if (matched != null) {
                awaitCount(db, "SELECT COUNT(*) FROM outbox_event WHERE event_id=? AND status='PUBLISHED'",
                        matched.eventId(), 1);
                return matched;
            }
        }
        throw new AssertionError("No published " + type + " for order " + orderId);
    }

    private void awaitCount(JdbcTemplate db, String query, Object key, int expected) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < until && db.queryForObject(query, Integer.class, key) != expected) {
            Thread.sleep(100);
        }
        assertThat(db.queryForObject(query, Integer.class, key)).as(query).isEqualTo(expected);
    }

    private PackagedTradeService order(Path jar, String phase, int workerId, String catalog, String inventory,
            String broker) throws Exception {
        return new PackagedTradeService(jar, phase, work, ORDERS.dataSource(), broker, "--spring.flyway.enabled=true",
                "--emall.id.worker-id=" + workerId, "--emall.events.topic=" + TOPIC,
                "--emall.downstream.product-url=" + catalog, "--emall.downstream.inventory-url=" + inventory,
                "--emall.http-client.total-timeout=20s", "--emall.http-client.read-timeout=5s");
    }

    private Path artifact(String module) {
        return Path.of("..", module, "target", module + "-0.1.0-SNAPSHOT.jar");
    }

    private JsonNode checkout(PackagedTradeService node, String request) throws Exception {
        var result = post(node, "/api/orders", Map.of("requestId", request, "userId", 101, "skuId", SKU, "quantity", 2,
                "clientType", "WEB", "deviceId", "roll", "channel", "web"));
        assertThat(result.required("status").asText()).isEqualTo("CREATED");
        assertThat(result.required("payableAmount").decimalValue()).isEqualByComparingTo(TOTAL);
        return result;
    }

    private JsonNode post(PackagedTradeService node, String path, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.address() + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return send(request);
    }

    private String getStatus(PackagedTradeService node, long orderId) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.address() + "/api/orders/" + orderId))
                .timeout(Duration.ofSeconds(10)).GET().build();
        return send(request).required("status").asText();
    }

    private JsonNode send(HttpRequest request) throws Exception {
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("%s: %s", request.uri().getPath(), response.body()).isBetween(200, 299);
        var result = json.readTree(response.body());
        assertThat(result.required("success").asBoolean()).as(response.body()).isTrue();
        return result.required("data");
    }
}
