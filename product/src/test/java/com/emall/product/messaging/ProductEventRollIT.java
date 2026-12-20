package com.emall.product.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.ProductChangedEventPayload;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.emall.testsupport.PackagedTradeService;
import com.emall.testsupport.RedisContractCache;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfSystemProperty(named = "emall.product.previous-jar", matches = ".+")
class ProductEventRollIT {
    private static final TopicPartition EVENTS = new TopicPartition("catalog-changes", 0);
    private static final TopicPartition DLT = new TopicPartition(EVENTS.topic() + ".dlt", 0);
    private static final String LEGACY_ID = "product-before-sequences";
    @TempDir
    static Path work;
    @TempDir
    static Path searchWork;
    @TempDir
    static Path cacheWork;
    @RegisterExtension
    static final MySqlContractDatabase PRODUCT = new MySqlContractDatabase(() -> work, false);
    @RegisterExtension
    static final MySqlContractDatabase SEARCH = new MySqlContractDatabase(() -> searchWork, false);
    @RegisterExtension
    static final RedisContractCache CACHE = new RedisContractCache(() -> cacheWork);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @Test
    void previousAndCurrentCatalogEventsSurviveRollbackAndColdReplay() throws Exception {
        var old = Path.of(System.getProperty("emall.product.previous-jar"));
        var current = Path.of("target/product-0.1.0-SNAPSHOT.jar");
        assertThat(System.getProperty("emall.search.previous-jar")).as("archived search reader").isNotBlank();
        var search = Path.of(System.getProperty("emall.search.previous-jar"));
        var publisher = "com.emall.common.outbox.OutboxPublisherSupport";
        assertThat(PackagedTradeService.commonBytecode(old, publisher))
                .isNotEqualTo(PackagedTradeService.commonBytecode(current, publisher));
        KafkaContractBroker.run(work.resolve("broker"), broker -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
                admin.createTopics(
                        List.of(new NewTopic(EVENTS.topic(), 1, (short) 1), new NewTopic(DLT.topic(), 1, (short) 1)))
                        .all().get(15, TimeUnit.SECONDS);
            }
            publishLegacyBaseline(broker);
            try (var oldPublisher = catalog(old, "previous", broker)) {
                patch(oldPublisher, "price", "price", new BigDecimal("129.90"), 1);
            }
            try (var upgraded = catalog(current, "current", broker)) {
                patch(upgraded, "title", "title", "current title", 2);
                patch(upgraded, "price", "price", new BigDecimal("124.59"), 3);
            }
            var wires = checkPublished(broker);
            String stale = injectDuplicateAndLateLegacyEvent(broker, wires);
            try (var rollback = catalog(old, "rollback", broker)) {
                patch(rollback, "status", "status", "OFF_SALE", 4);
            }
            replay(search, broker, "first-index", stale, 1);
            replay(search, broker, "cold-index", stale, 2);
        });
    }

    private PackagedTradeService catalog(Path jar, String name, String broker) throws Exception {
        return new PackagedTradeService(jar, name, work, PRODUCT.dataSource(), broker, CACHE,
                "--spring.flyway.enabled=true", "--emall.events.product-topic=" + EVENTS.topic(),
                "--emall.id.worker-id=17");
    }

    private void patch(PackagedTradeService service, String path, String field, Object value, int version)
            throws Exception {
        service.awaitReady(http);
        var request = HttpRequest.newBuilder(URI.create(service.address() + "/api/products/10001/" + path))
                .timeout(Duration.ofSeconds(20)).header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(json.writeValueAsString(Map.of(field, value))))
                .build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        var body = json.readTree(response.body());
        assertThat(body.required("success").asBoolean()).as(response.body()).isTrue();
        var db = new JdbcTemplate(PRODUCT.dataSource());
        await(service,
                () -> db.queryForObject(
                        "SELECT COUNT(*) FROM outbox_event WHERE status='PUBLISHED' " + "AND aggregate_id='10001'",
                        Integer.class) == version);
        if (version == 4) {
            assertThat(body.required("data").required("title").asText()).isEqualTo("current title");
            assertThat(body.required("data").required("price").decimalValue()).isEqualByComparingTo("124.59");
        }
    }

    private void publishLegacyBaseline(String broker) throws Exception {
        String wire = """
                {"eventId":"%s","aggregateType":"Product","aggregateId":"10001","eventType":"%s",
                 "createdAt":"2025-01-01T00:00:00Z","payload":{"skuId":10001,"title":"legacy catalog",
                 "category":"digital","price":400.00,"saleable":true,"updatedAt":"2025-01-01T00:00:00Z"}}
                """.formatted(LEGACY_ID, EventTypes.PRODUCT_CHANGED);
        var event = json.readValue(wire, OutboxEvent.class);
        EventContractRegistry.validate(event);
        assertThat(event.aggregateVersion()).isZero();
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", broker, "acks", "all"),
                new StringSerializer(), new StringSerializer())) {
            var seed = new ProducerRecord<>(EVENTS.topic(), 0, "10001", wire);
            assertThat(producer.send(seed).get(10, TimeUnit.SECONDS).offset()).isZero();
        }
    }

    private List<String> checkPublished(String broker) throws Exception {
        var db = new JdbcTemplate(PRODUCT.dataSource());
        var ids = db.queryForList("SELECT event_id FROM outbox_event ORDER BY aggregate_version", String.class);
        assertThat(ids).hasSize(3).doesNotHaveDuplicates();
        try (var reader = reader(broker, "check-wire")) {
            reader.assign(List.of(EVENTS));
            reader.seek(EVENTS, 1);
            var values = new ArrayList<String>();
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (values.size() < 3 && System.nanoTime() < until) {
                for (var record : reader.poll(Duration.ofMillis(250))) {
                    var event = json.readValue(record.value(), OutboxEvent.class);
                    EventContractRegistry.validate(event);
                    assertThat(record.key()).isEqualTo("10001");
                    assertThat(event.eventType()).isEqualTo(EventTypes.PRODUCT_CHANGED);
                    assertThat(event.schemaVersion()).isEqualTo(2);
                    assertThat(event.aggregateId()).isEqualTo("10001");
                    assertThat(event.aggregateVersion()).isEqualTo(values.size() + 1L);
                    assertThat(event.eventId()).isEqualTo(ids.get(values.size()));
                    var product = ProductChangedEventPayload.from(event);
                    assertThat(product.skuId()).isEqualTo(10001);
                    assertThat(product.price()).isEqualByComparingTo(values.size() == 2 ? "124.59" : "129.90");
                    values.add(record.value());
                }
            }
            assertThat(values).hasSize(3);
            return values;
        }
    }

    private String injectDuplicateAndLateLegacyEvent(String broker, List<String> values) throws Exception {
        var legacy = (ObjectNode) json.readTree(values.get(0));
        legacy.put("eventId", "late-product-v1");
        legacy.remove(List.of("schemaVersion", "aggregateVersion", "producer", "producerVersion", "occurredAt"));
        ((ObjectNode) legacy.required("payload")).remove(List.of("status", "spuId"));
        String late = json.writeValueAsString(legacy);
        EventContractRegistry.validate(json.readValue(late, OutboxEvent.class));
        try (var producer = new KafkaProducer<>(Map.of("bootstrap.servers", broker, "acks", "all"),
                new StringSerializer(), new StringSerializer())) {
            for (var wire : List.of(values.get(1), late)) {
                producer.send(new ProducerRecord<>(EVENTS.topic(), 0, "10001", wire)).get(10, TimeUnit.SECONDS);
            }
        }
        return late;
    }

    private void replay(Path search, String broker, String group, String stale, int rejected) throws Exception {
        var partitions = Set.of(EVENTS);
        try (var offsets = reader(broker, group)) {
            offsets.assign(partitions);
            offsets.commitSync(Map.of(EVENTS, new OffsetAndMetadata(0)));
            long end = offsets.endOffsets(partitions).get(EVENTS);
            assertThat(end).isEqualTo(7);
            try (var consumer = new PackagedTradeService(search, group, work, SEARCH.dataSource(), broker,
                    "--spring.flyway.enabled=true", "--emall.search.engine=jdbc",
                    "--spring.data.elasticsearch.repositories.enabled=false",
                    "--emall.events.product-topic=" + EVENTS.topic(), "--emall.events.product-dlt-topic=" + DLT.topic(),
                    "--spring.kafka.consumer.group-id=" + group,
                    "--spring.kafka.consumer.auto-offset-reset=earliest")) {
                consumer.awaitReady(http);
                await(consumer, () -> offsets.committed(partitions).get(EVENTS).offset() == end);
                var index = new JdbcTemplate(SEARCH.dataSource());
                var row = index.queryForMap("SELECT * FROM search_document WHERE sku_id=10001");
                assertThat(row.get("title")).isEqualTo("current title");
                assertThat((BigDecimal) row.get("price")).isEqualByComparingTo("124.59");
                assertThat(((Number) row.get("event_version")).longValue()).isEqualTo(4L);
                assertThat(
                        index.queryForObject("SELECT saleable FROM search_document WHERE sku_id=10001", Boolean.class))
                        .isFalse();
                var product = new JdbcTemplate(PRODUCT.dataSource());
                var processed =
                        new ArrayList<>(product.queryForList("SELECT event_id FROM outbox_event", String.class));
                processed.add(LEGACY_ID);
                assertThat(index.queryForList("SELECT message_id FROM processed_message WHERE status='PROCESSED'",
                        String.class)).containsExactlyInAnyOrderElementsOf(processed);
                assertThat(index.queryForObject("SELECT aggregate_version FROM consumed_aggregate_version "
                        + "WHERE aggregate_id='10001' AND aggregate_type='Product'", Long.class)).isEqualTo(4);
                assertThat(offsets.endOffsets(Set.of(DLT)).get(DLT)).isEqualTo(rejected);
                offsets.assign(Set.of(DLT));
                offsets.seek(DLT, rejected - 1L);
                assertThat(offsets.poll(Duration.ofSeconds(10)).records(DLT)).singleElement().satisfies(record -> {
                    assertThat(record.value()).isEqualTo(stale);
                    assertThat(record.key()).isEqualTo("10001");
                });
            }
        }
    }

    private KafkaConsumer<String, String> reader(String broker, String group) {
        return new KafkaConsumer<>(Map.of("bootstrap.servers", broker, "group.id", group, "enable.auto.commit", false,
                "default.api.timeout.ms", 10000), new StringDeserializer(), new StringDeserializer());
    }

    private void await(PackagedTradeService node, BooleanSupplier done) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(90).toNanos();
        while (!done.getAsBoolean()) {
            node.requireLive();
            if (System.nanoTime() >= until) {
                throw new AssertionError(node.tail());
            }
            Thread.sleep(200);
        }
    }
}
