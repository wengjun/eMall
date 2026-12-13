package com.emall.payment.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.payment.security.PaymentCallbackVerifier;
import com.emall.payment.security.PaymentSecurityProperties;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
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

@EnabledIfSystemProperty(named = "emall.payment.previous-jar", matches = ".+")
class PaymentEventRollIT {
    private static final String TOPIC = "payment-roll";
    private static final TopicPartition PARTITION = new TopicPartition(TOPIC, 0);
    private static final TopicPartition DLT = new TopicPartition(TOPIC + ".dlt", 0);
    private static final BigDecimal AMOUNT = new BigDecimal("3999.00");
    @TempDir
    static Path work;
    @TempDir
    static Path orders;
    @TempDir
    static Path catalog;
    @TempDir
    static Path stock;
    @RegisterExtension
    static final MySqlContractDatabase PAYMENT = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final MySqlContractDatabase ORDER = new MySqlContractDatabase(() -> orders, false);
    @RegisterExtension
    static final MySqlContractDatabase PRODUCT = new MySqlContractDatabase(() -> catalog, false);
    @RegisterExtension
    static final MySqlContractDatabase INVENTORY = new MySqlContractDatabase(() -> stock, false);
    private final ObjectMapper json =
            new ObjectMapper().findAndRegisterModules().enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
    private final String secret = UUID.randomUUID().toString();

    @Test
    void previousAndCurrentPaymentEventsConfirmThroughKafkaWithoutRepeatingStockOrLedgerWrites() throws Exception {
        var oldPay = Path.of(System.getProperty("emall.payment.previous-jar"));
        assertThat(System.getProperty("emall.order.previous-jar")).as("pinned order consumer").isNotBlank();
        var oldOrder = Path.of(System.getProperty("emall.order.previous-jar"));
        String publisher = "com.emall.common.outbox.OutboxPublisherSupport";
        assertThat(PackagedTradeService.commonBytecode(oldPay, publisher))
                .isNotEqualTo(PackagedTradeService.commonBytecode(artifact("payment"), publisher));
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1), new NewTopic(DLT.topic(), 1, (short) 1)))
                        .all().get(15, TimeUnit.SECONDS);
            }
            try (var product = service(artifact("product"), "catalog", PRODUCT, broker, 71);
                    var inventory = service(artifact("inventory"), "stock", INVENTORY, broker, 72)) {
                product.awaitReady(http);
                inventory.awaitReady(http);
                long second;
                try (var current = order(artifact("order"), "order-new", broker, product, inventory)) {
                    current.awaitReady(http);
                    long first = checkout(current, "first");
                    second = checkout(current, "second");
                    product.close();
                    purchaseAndRefund(oldPay, "pay-old", broker, current, first, true);
                    verifyState(1);
                }
                try (var previous = order(oldOrder, "order-old", broker, product, inventory)) {
                    previous.awaitReady(http);
                    waitForCheckpoint(broker, "order-old", previous);
                    verifyState(1);
                    purchaseAndRefund(artifact("payment"), "pay-new", broker, previous, second, false);
                    verifyState(2);
                }
                try (var replay = order(artifact("order"), "order-replay", broker, product, inventory)) {
                    replay.awaitReady(http);
                    waitForCheckpoint(broker, "order-replay", replay);
                    verifyState(2);
                }
            }
        });
    }

    private long checkout(PackagedTradeService node, String key) throws Exception {
        var created = post(node, "/api/orders", Map.of("requestId", key, "userId", 81, "skuId", 10001, "quantity", 1));
        assertThat(created.required("status").asText()).isEqualTo("CREATED");
        assertThat(created.required("payableAmount").decimalValue()).isEqualByComparingTo(AMOUNT);
        return created.required("orderId").longValue();
    }

    private void purchaseAndRefund(Path jar, String name, String broker, PackagedTradeService order, long orderId,
            boolean historical) throws Exception {
        String path = "/api/orders/" + orderId + "/payment-snapshot";
        var snapshot = http.send(HttpRequest.newBuilder(URI.create(order.address() + path))
                .timeout(Duration.ofSeconds(10)).GET().build(), HttpResponse.BodyHandlers.ofByteArray());
        assertThat(snapshot.statusCode()).isEqualTo(200);
        // Serve the real checkout snapshot, but make the synchronous confirmation path
        // unreachable.
        var readOnly = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        readOnly.createContext("/", exchange -> {
            try (exchange) {
                if (!exchange.getRequestMethod().equals("GET") || !exchange.getRequestURI().getPath().equals(path)) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, snapshot.body().length);
                exchange.getResponseBody().write(snapshot.body());
            }
        });
        readOnly.start();
        try (var pay = service(jar, name, PAYMENT, broker, 74, "--emall.events.topic=" + TOPIC,
                "--emall.downstream.order-url=http://127.0.0.1:" + readOnly.getAddress().getPort(),
                "--emall.payment.security.callback-secrets.mock=" + secret)) {
            pay.awaitReady(http);
            var created = post(pay, "/api/payments",
                    Map.of("requestId", name, "orderId", orderId, "userId", 81, "amount", AMOUNT, "channel", "mock"));
            long paymentId = created.required("paymentId").longValue();
            var timestamp = Instant.now();
            String trade = "test-pay-" + paymentId;
            var security = new PaymentSecurityProperties();
            security.setCallbackSecrets(Map.of("mock", secret));
            String signature = new PaymentCallbackVerifier(security, Clock.systemUTC()).sign("mock", trade, paymentId,
                    AMOUNT, timestamp, name);
            var callback = Map.of("channel", "mock", "channelTradeNo", trade, "paidAmount", AMOUNT, "timestamp",
                    timestamp.toString(), "nonce", name, "signature", signature);
            String prefix = "/api/payments/" + paymentId;
            var reply = exchange(pay, prefix + "/callbacks", callback);
            if (historical && reply.statusCode() == 500) {
                // The pinned publisher can report the downstream 503 after committing the
                // payment.
                assertThat(pay.tail()).contains("503 Service Unavailable");
            } else {
                assertThat(data(pay, prefix + "/callbacks", reply).required("status").asText()).isEqualTo("SUCCEEDED");
            }
            var db = new JdbcTemplate(PAYMENT.dataSource());
            assertThat(count(db, "SELECT COUNT(*) FROM payment_order WHERE payment_id=? AND status='SUCCEEDED' "
                    + "AND order_confirmed=false", paymentId)).isOne();
            var ordersDb = new JdbcTemplate(ORDER.dataSource());
            await("order paid by Kafka", order, () -> count(ordersDb,
                    "SELECT COUNT(*) FROM order_record WHERE order_id=? AND status='PAID'", orderId) == 1);
            post(pay, prefix + "/refund", Map.of());
            await("both payment events published", pay,
                    () -> count(db, "SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=? AND status='PUBLISHED'",
                            Long.toString(paymentId)) == 2);
            verifyWire(broker, orderId, paymentId);
        } finally {
            readOnly.stop(0);
        }
    }

    private void verifyWire(String broker, long orderId, long paymentId) throws Exception {
        var db = new JdbcTemplate(PAYMENT.dataSource());
        var expected =
                db.queryForList("SELECT event_id FROM outbox_event WHERE aggregate_id=? ORDER BY aggregate_version",
                        String.class, Long.toString(paymentId));
        assertThat(expected).hasSize(2);
        Set<String> seen = new HashSet<>();
        try (var reader = reader(broker, "wire-observer")) {
            reader.assign(List.of(PARTITION));
            reader.seek(PARTITION, 0);
            long end = reader.endOffsets(List.of(PARTITION)).get(PARTITION);
            long until = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (reader.position(PARTITION) < end && System.nanoTime() < until) {
                for (var record : reader.poll(Duration.ofMillis(250))) {
                    if (!Long.toString(paymentId).equals(record.key())) {
                        continue;
                    }
                    var event = json.readValue(record.value(), OutboxEvent.class);
                    EventContractRegistry.validate(event);
                    var payload = PaymentEventPayload.from(event);
                    assertThat(event.aggregateId()).isEqualTo(record.key());
                    assertThat(payload.paymentId()).isEqualTo(paymentId);
                    assertThat(payload.orderId()).isEqualTo(orderId);
                    assertThat(payload.channelTradeNo()).isEqualTo("test-pay-" + paymentId);
                    assertThat(payload.amount()).isEqualByComparingTo(AMOUNT);
                    assertThat(payload.currency()).isEqualTo("CNY");
                    boolean succeeded = event.aggregateVersion() == 1;
                    assertThat(event.aggregateVersion()).isIn(1L, 2L);
                    assertThat(event.eventId()).isEqualTo(expected.get(succeeded ? 0 : 1));
                    assertThat(event.eventType())
                            .isEqualTo(succeeded ? EventTypes.PAYMENT_SUCCEEDED : EventTypes.PAYMENT_REFUNDED);
                    assertThat(payload.status()).isEqualTo(succeeded ? "SUCCEEDED" : "REFUNDED");
                    if (seen.add(event.eventId())) {
                        assertThat(seen.size()).isEqualTo((int) event.aggregateVersion());
                    }
                }
            }
            assertThat(reader.position(PARTITION)).isEqualTo(end);
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(expected);
        var ordersDb = new JdbcTemplate(ORDER.dataSource());
        assertThat(count(ordersDb, "SELECT COUNT(*) FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                expected.get(0))).isOne();
        assertThat(count(ordersDb,
                "SELECT COUNT(*) FROM order_payment_confirmation WHERE order_id=? AND payment_id=? "
                        + "AND channel_trade_no=? AND paid_amount=?",
                orderId, paymentId, "test-pay-" + paymentId, AMOUNT)).isOne();
        var legs = db.queryForList(
                "SELECT CONCAT(business_type,':',direction,':',account_code) FROM payment_ledger_entry "
                        + "WHERE payment_id=? AND order_id=? AND amount=? AND currency='CNY'",
                String.class, paymentId, orderId, AMOUNT);
        assertThat(legs).containsExactlyInAnyOrder("PAYMENT:DEBIT:CHANNEL_CASH", "PAYMENT:CREDIT:USER_PAYABLE",
                "REFUND:DEBIT:USER_PAYABLE", "REFUND:CREDIT:CHANNEL_CASH");
    }

    private void verifyState(int paid) {
        var db = new JdbcTemplate(ORDER.dataSource());
        assertThat(count(db, "SELECT COUNT(*) FROM order_record WHERE status='PAID'")).isEqualTo(paid);
        assertThat(count(db, "SELECT COUNT(*) FROM order_payment_confirmation")).isEqualTo(paid);
        assertThat(count(db, "SELECT COUNT(*) FROM outbox_event WHERE event_type=?", EventTypes.ORDER_PAID))
                .isEqualTo(paid);
        var inventory = new JdbcTemplate(INVENTORY.dataSource());
        assertThat(inventory.queryForMap("SELECT reserved,sold FROM inventory_item WHERE sku_id=10001"))
                .containsEntry("reserved", (long) (2 - paid)).containsEntry("sold", (long) paid);
        assertThat(count(inventory, "SELECT COUNT(*) FROM inventory_stock_ledger WHERE operation='STOCK_CONFIRMED'"))
                .isEqualTo(paid);
        var payments = new JdbcTemplate(PAYMENT.dataSource());
        assertThat(count(payments, "SELECT COUNT(*) FROM payment_ledger_entry")).isEqualTo(4 * paid);
        assertThat(count(payments, "SELECT COUNT(*) FROM payment_order WHERE status='REFUNDED'")).isEqualTo(paid);
    }

    private PackagedTradeService order(Path jar, String group, String broker, PackagedTradeService product,
            PackagedTradeService inventory) throws Exception {
        try (var offsets = reader(broker, group)) {
            offsets.assign(List.of(PARTITION));
            offsets.commitSync(Map.of(PARTITION, new OffsetAndMetadata(0)));
            assertThat(offsets.committed(Set.of(PARTITION)).get(PARTITION).offset()).isZero();
        }
        return service(jar, group, ORDER, broker, 73, "--emall.events.payment-topic=" + TOPIC,
                "--spring.kafka.consumer.group-id=" + group, "--spring.kafka.consumer.auto-offset-reset=none",
                "--emall.downstream.product-url=" + product.address(),
                "--emall.downstream.inventory-url=" + inventory.address(), "--emall.http-client.total-timeout=20s",
                "--emall.http-client.read-timeout=5s");
    }

    private void waitForCheckpoint(String broker, String group, PackagedTradeService node) throws Exception {
        try (var offsets = reader(broker, group)) {
            var partitions = Set.of(PARTITION);
            long end = offsets.endOffsets(partitions).get(PARTITION);
            assertThat(end).isGreaterThanOrEqualTo(2);
            await("replay reached partition end", node,
                    () -> offsets.committed(partitions).get(PARTITION).offset() == end);
            assertThat(offsets.endOffsets(List.of(DLT)).get(DLT)).isZero();
        }
    }

    private KafkaConsumer<String, String> reader(String broker, String group) {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", broker, "group.id", group, "enable.auto.commit", false,
                "default.api.timeout.ms", 10000), new StringDeserializer(), new StringDeserializer());
    }

    private int count(JdbcTemplate db, String sql, Object... args) {
        return db.queryForObject(sql, Integer.class, args);
    }

    private void await(String detail, PackagedTradeService node, BooleanSupplier satisfied) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (!satisfied.getAsBoolean()) {
            node.requireLive();
            if (System.nanoTime() >= until) {
                throw new AssertionError(detail + ": " + node.tail());
            }
            Thread.sleep(200);
        }
    }

    private PackagedTradeService service(Path jar, String name, MySqlContractDatabase db, String broker, int worker,
            String... extra) throws Exception {
        var options =
                new java.util.ArrayList<>(List.of("--spring.flyway.enabled=true", "--emall.id.worker-id=" + worker));
        options.addAll(List.of(extra));
        return new PackagedTradeService(jar, name, work, db.dataSource(), broker, options.toArray(String[]::new));
    }

    private Path artifact(String module) {
        return Path.of("..", module, "target", module + "-0.1.0-SNAPSHOT.jar");
    }

    private JsonNode post(PackagedTradeService node, String path, Object body) throws Exception {
        return data(node, path, exchange(node, path, body));
    }

    private HttpResponse<String> exchange(PackagedTradeService node, String path, Object body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(node.address() + path)).timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))).build();
        return http.send(request, HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode data(PackagedTradeService node, String path, HttpResponse<String> response) throws Exception {
        if (response.statusCode() < 200 || response.statusCode() > 299) {
            throw new AssertionError(
                    path + " returned " + response.statusCode() + ": " + response.body() + "\n" + node.tail());
        }
        var result = json.readTree(response.body());
        assertThat(result.required("success").asBoolean()).as(response.body()).isTrue();
        return result.required("data");
    }
}
