package com.emall.inventory.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.GroupIdNotFoundException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

@EnabledIfSystemProperty(named = "emall.inventory.previous-jar", matches = ".+")
class InventoryRollingUpgradeIT {
    static final String TOPIC = "roll-order";
    static final String GROUP = "roll-inventory";
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();

    @Test
    void handoffKeepsOffsetsAndLateLegacyCannotReleaseStock() throws Exception {
        var oldJar = Path.of(System.getProperty("emall.inventory.previous-jar"));
        assertThat(System.getProperty("emall.inventory.bridge-jar")).as("inventory compatibility release").isNotBlank();
        var bridge = Path.of(System.getProperty("emall.inventory.bridge-jar"));
        var newJar = Path.of(System.getProperty("emall.inventory.current-jar", "target/inventory-0.1.0-SNAPSHOT.jar"));
        var legacyGuard = PackagedInventoryNode.guardBytecode(oldJar);
        assertThat(Arrays.equals(legacyGuard, PackagedInventoryNode.guardBytecode(bridge)))
                .as("the bridge must not run the unprotected legacy guard").isFalse();
        assertThat(Arrays.equals(legacyGuard, PackagedInventoryNode.guardBytecode(newJar)))
                .as("the current consumer must not run the unprotected legacy guard").isFalse();
        try (var previous = new java.util.zip.ZipFile(bridge.toFile());
                var current = new java.util.zip.ZipFile(newJar.toFile())) {
            var entry = "BOOT-INF/classes/com/emall/inventory/messaging/OrderFailureEventConsumer.class";
            assertThat(previous.getInputStream(previous.getEntry(entry)).readAllBytes())
                    .isNotEqualTo(current.getInputStream(current.getEntry(entry)).readAllBytes());
        }
        var sql = new JdbcTemplate(MYSQL.dataSource());
        sql.update("INSERT INTO inventory_item (sku_id,total,reserved,sold,updated_at) VALUES (931,10,6,0,NOW(6))");
        for (var id : List.of("old0", "old1", "cut0", "cut1", "after", "held")) {
            sql.update("""
                    INSERT INTO inventory_reservation
                    (request_id,sku_id,quantity,status,reason,expires_at,created_at,updated_at)
                    VALUES (?,931,1,'RESERVED','',DATE_ADD(NOW(6), INTERVAL 1 DAY),NOW(6),NOW(6))
                    """, id);
        }
        KafkaContractBroker.run(work.resolve("broker"), broker -> roll(broker, oldJar, bridge, newJar, sql));
    }

    private void roll(String broker, Path oldJar, Path bridge, Path newJar, JdbcTemplate sql) throws Exception {
        Map<String, Object> config =
                Map.of("bootstrap.servers", broker, "request.timeout.ms", 5000, "default.api.timeout.ms", 10000);
        try (var admin = Admin.create(config);
                var producer = new KafkaProducer<String, String>(Map.of("bootstrap.servers", broker, "acks", "all"),
                        new StringSerializer(), new StringSerializer())) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 2, (short) 1), new NewTopic(TOPIC + ".dlt", 2, (short) 1)))
                    .all().get(15, TimeUnit.SECONDS);
            String[] historical = {wire(0, "old0", "old0", 0), wire(1, "old1", "old1", 0)};
            try (var old = new PackagedInventoryNode(oldJar, "roll-legacy", work, MYSQL.dataSource(), broker)) {
                await(() -> owners(admin).equals(Map.of(0, "roll-legacy", 1, "roll-legacy")), old);
                for (int p = 0; p < 2; p++) {
                    send(producer, p, historical[p], 0);
                    awaitOffset(admin, p, 1, old);
                }
                assertThat(reserved(sql)).isEqualTo(4);
            }
            // Do not publish a positive baseline until the unprotected consumer has exited.
            try (var old = new PackagedInventoryNode(bridge, "roll-old", work, MYSQL.dataSource(), broker)) {
                await(() -> owners(admin).equals(Map.of(0, "roll-old", 1, "roll-old")), old);
                try (var next = new PackagedInventoryNode(newJar, "roll-new", work, MYSQL.dataSource(), broker)) {
                    await(() -> owners(admin).values().containsAll(List.of("roll-old", "roll-new")), old, next);
                    var assignments = owners(admin);
                    int moved = assignments.entrySet().stream().filter(e -> e.getValue().equals("roll-old")).findFirst()
                            .orElseThrow().getKey();
                    for (int p = 0; p < 2; p++) {
                        send(producer, p, historical[p], 1);
                        send(producer, p, wire(p, "cut" + p, "cut" + p, 8), 2);
                        awaitOffset(admin, p, 3, old, next);
                        var unsafe = wire(p, "during-" + p, "held", 0);
                        send(producer, p, unsafe, 3);
                        awaitOffset(admin, p, 4, old, next);
                        verifyDeadLetter(broker, p, 0, unsafe);
                        // Both releases must fence late legacy events, but only the current one records
                        // the SKU.
                        Long expectedOwner = p == moved ? null : 931L;
                        assertThat(sql.queryForObject("""
                                SELECT shard_owner FROM consumed_aggregate_version
                                WHERE aggregate_id=? AND aggregate_version=8 AND event_id=?
                                """, Long.class, key(p), "cut" + p)).isEqualTo(expectedOwner);
                        assertThat(receiptOwner(sql, "cut" + p)).isEqualTo(expectedOwner);
                        assertThat(receiptOwner(sql, "old" + p)).isNull();
                    }
                    assertThat(owners(admin)).isEqualTo(assignments);
                    assertThat(reserved(sql)).isEqualTo(2);
                    old.close();
                    await(() -> owners(admin).equals(Map.of(0, "roll-new", 1, "roll-new")), next);
                    send(producer, moved, wire(moved, "after", "after", 9), 4);
                    send(producer, moved, wire(moved, "stale", "held", 7), 5);
                    String late = wire(moved, "delayed", "held", 0);
                    send(producer, moved, late, 6);
                    awaitOffset(admin, moved, 7, next);
                    verifyDeadLetter(broker, moved, 1, late);
                    assertThat(reserved(sql)).isOne();
                    assertThat(receiptOwner(sql, "after")).isEqualTo(931L);
                    assertThat(sql.queryForObject("""
                            SELECT shard_owner FROM consumed_aggregate_version
                            WHERE aggregate_id=? AND aggregate_version=9 AND event_id='after'
                            """, Long.class, key(moved))).isNull();
                    assertThat(sql.queryForObject("SELECT status FROM inventory_reservation WHERE request_id='held'",
                            String.class)).isEqualTo("RESERVED");
                    assertThat(sql.queryForObject("""
                            SELECT COUNT(*) FROM inventory_stock_ledger WHERE sku_id=931 AND operation='STOCK_RELEASED'
                            """, Integer.class)).isEqualTo(5);
                }
            }
        }
    }

    private Long receiptOwner(JdbcTemplate sql, String id) {
        return sql.queryForObject("SELECT shard_owner FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                Long.class, id);
    }

    private int reserved(JdbcTemplate sql) {
        return sql.queryForObject("SELECT reserved FROM inventory_item WHERE sku_id=931", Integer.class);
    }

    private String key(int partition) {
        return Integer.toString(9310 + partition);
    }

    private String wire(int partition, String id, String reservation, long version) throws Exception {
        var payload =
                new OrderEventPayload(Long.parseLong(key(partition)), 81, 931, 1, "WEB", "test", "test", BigDecimal.ONE,
                        BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, "CNY", 1, "", reservation, "CANCELLED");
        var event = OutboxEvent.create(id, "Order", key(partition), EventTypes.ORDER_CANCELLED, "order", "1", payload);
        ObjectNode wire = json.valueToTree(version == 0 ? event : event.withAggregateVersion(version));
        if (version == 0) {
            wire.remove(List.of("schemaVersion", "aggregateVersion", "producer", "producerVersion", "occurredAt"));
        }
        return json.writeValueAsString(wire);
    }

    private void send(KafkaProducer<String, String> producer, int p, String wire, int expectedOffset) throws Exception {
        var record = new ProducerRecord<>(TOPIC, p, key(p), wire);
        assertThat(producer.send(record).get(15, TimeUnit.SECONDS).offset()).isEqualTo(expectedOffset);
    }

    private void verifyDeadLetter(String broker, int p, int offset, String wire) {
        var dlt = new TopicPartition(TOPIC + ".dlt", p);
        try (var consumer =
                new KafkaConsumer<String, String>(Map.of("bootstrap.servers", broker, "enable.auto.commit", false),
                        new StringDeserializer(), new StringDeserializer())) {
            consumer.assign(List.of(dlt));
            consumer.seek(dlt, offset);
            assertThat(consumer.endOffsets(List.of(dlt)).get(dlt)).isEqualTo(offset + 1L);
            var records = consumer.poll(Duration.ofSeconds(15)).records(dlt);
            assertThat(records).singleElement().satisfies(record -> {
                assertThat(record.key()).isEqualTo(key(p));
                assertThat(record.value()).isEqualTo(wire);
            });
        }
    }

    private Map<Integer, String> owners(Admin admin) throws Exception {
        try {
            var group = admin.describeConsumerGroups(List.of(GROUP)).all().get(10, TimeUnit.SECONDS).get(GROUP);
            var result = new HashMap<Integer, String>();
            if (group.state() == ConsumerGroupState.STABLE) {
                for (var member : group.members()) {
                    for (var p : member.assignment().topicPartitions()) {
                        assertThat(p.topic()).isEqualTo(TOPIC);
                        String id = member.clientId();
                        assertThat(id).matches("roll-(legacy|old|new)(-.*)?");
                        result.put(p.partition(), id.replaceFirst("^(roll-(?:legacy|old|new)).*$", "$1"));
                    }
                }
            }
            return result;
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof GroupIdNotFoundException) {
                return Map.of();
            }
            throw ex;
        }
    }

    private void awaitOffset(Admin admin, int p, long offset, PackagedInventoryNode... nodes) throws Exception {
        await(() -> {
            var offsets =
                    admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
            var committed = offsets.get(new TopicPartition(TOPIC, p));
            return committed != null && committed.offset() == offset;
        }, nodes);
    }

    private void await(Check check, PackagedInventoryNode... nodes) throws Exception {
        long until = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        while (System.nanoTime() < until) {
            for (var node : nodes) {
                node.requireLive();
            }
            if (check.ready()) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError(
                "Kafka assignment or committed offset did not converge: " + nodes[nodes.length - 1].tail());
    }

    private interface Check {
        boolean ready() throws Exception;
    }
}
