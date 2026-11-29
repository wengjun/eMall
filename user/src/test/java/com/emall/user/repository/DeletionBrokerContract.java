package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.emall.common.event.AccountLifecycleEventPayload;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.UserProfileLifecycleEventPayload;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.user.messaging.UserOutboxPublisher;
import com.emall.user.service.MobileReleaseJob;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;

@SpringBootTest(properties = {"emall.storage=jdbc", "spring.flyway.enabled=true", "emall.user.release-delay=PT1H",
        "emall.events.outbox-publish-delay=PT1H", "emall.events.identity-topic=erase.commands",
        "emall.events.user-profile-topic=erase.receipts"})
abstract class DeletionBrokerContract {
    @Autowired
    JdbcTemplate sql;
    @Autowired
    ObjectMapper json;
    @Autowired
    KafkaTemplate<String, String> producer;
    @Autowired
    ShardRouteIndex routes;
    @Autowired
    MobileReleaseJob releases;
    @Autowired
    UserOutboxPublisher publisher;
    @Autowired
    KafkaListenerEndpointRegistry listeners;

    abstract String bootstrapServers();

    @Test
    void unsupportedPayloadIsQuarantinedAtItsOriginalOffsetWithoutAdvancingTheProfile() throws Exception {
        int id = 7980;
        String mobile = "15500007980";
        var payload = new AccountLifecycleEventPayload(id, mobile, "test",
                ShardRouteIndex.lookupHash("identity-binding-v1:" + mobile), "DELETION_PENDING", "test");
        ObjectNode document = (ObjectNode) json
                .readTree(message(payload, 1, EventTypes.ACCOUNT_DELETION_REQUESTED, "broker-unsupported-schema"));
        String incompatible = document.put("schemaVersion", 99).toString();
        var bad = send(id, incompatible);
        try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrapServers()))) {
            awaitOffset(admin, bad);
            var record = readOnlyRecord("erase.commands.dlt");
            assertThat(record.key()).isEqualTo(Integer.toString(id));
            assertThat(record.value()).isEqualTo(incompatible);
            assertThat(record.partition()).isEqualTo(bad.partition());
            var headers = record.headers();
            assertThat(new String(headers.lastHeader(KafkaHeaders.DLT_ORIGINAL_TOPIC).value(), StandardCharsets.UTF_8))
                    .isEqualTo(bad.topic());
            assertThat(ByteBuffer.wrap(headers.lastHeader(KafkaHeaders.DLT_ORIGINAL_OFFSET).value()).getLong())
                    .isEqualTo(bad.offset());
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM user_account WHERE user_id=?", Long.class, id))
                    .isZero();
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM consumed_aggregate_version WHERE aggregate_id=?",
                    Long.class, Integer.toString(id))).isZero();
            var good = send(id, message(payload, 1, EventTypes.ACCOUNT_DELETION_REQUESTED, "broker-supported-schema"));
            awaitProcessed("broker-supported-schema");
            awaitOffset(admin, good);
        }
        assertThat(sql.queryForObject("SELECT aggregate_version FROM consumed_aggregate_version WHERE aggregate_id=?",
                Long.class, Integer.toString(id))).isOne();
        assertThat(sql.queryForObject("SELECT status FROM user_account WHERE user_id=?", String.class, id))
                .isEqualTo("CLOSED");
    }

    @Test
    void projectsDuplicateCommandsFromKafkaBeforePublishingACommittedDeletionReceipt() throws Exception {
        String mobile = "15500007961";
        int id = 7961;
        var payload = new AccountLifecycleEventPayload(id, mobile, "test",
                ShardRouteIndex.lookupHash("identity-binding-v1:" + mobile), "DELETION_PENDING", "test");
        routes.bindUnique("user-mobile", mobile, id);
        String deletion = message(payload, 1, EventTypes.ACCOUNT_DELETION_REQUESTED, "broker-erase-1");
        send(id, deletion);
        send(id, deletion);
        send(id, message(payload, 2, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED, "broker-erase-2"));
        awaitProcessed("broker-erase-2");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isZero();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(id);
        releases.recover();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).isEmpty();
        String reconciliation = message(payload, 3, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED, "broker-erase-3");
        send(id, reconciliation);
        var last = send(id, reconciliation);
        awaitProcessed("broker-erase-3");
        try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrapServers()))) {
            awaitOffset(admin, last);
            listeners.stop();
            routes.bindUnique("user-mobile", mobile, id + 1);
            var old = new AccountLifecycleEventPayload(id, mobile, "test", payload.bindingHash(), "PENDING_PROFILE",
                    "late registration");
            var late = send(id, message(old, 1, EventTypes.ACCOUNT_REGISTERED, "broker-late-registration"));
            listeners.start();
            awaitProcessed("broker-late-registration");
            awaitOffset(admin, late);
        }
        assertThat(sql.queryForObject("SELECT status FROM user_account WHERE user_id=?", String.class, id))
                .isEqualTo("CLOSED");
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(id + 1);
        assertThat(publisher.publishBatch(10)).isOne();
        var record = readOnlyRecord("erase.receipts");
        var event = json.readValue(record.value(), OutboxEvent.class);
        assertThat(record.key()).isEqualTo(Integer.toString(id));
        assertThat(event.eventType()).isEqualTo(EventTypes.USER_PROFILE_DELETION_COMPLETED);
        var receipt = UserProfileLifecycleEventPayload.from(event);
        assertThat(event.schemaVersion()).isEqualTo(3);
        assertThat(receipt.bindingReleaseConfirmed()).isTrue();
        assertThat(receipt.bindingHash()).isEqualTo(payload.bindingHash());
        assertThat(receipt.identityEventVersion()).isEqualTo(3);
        assertThat(
                sql.queryForObject("SELECT status FROM outbox_event WHERE event_id=?", String.class, event.eventId()))
                .isEqualTo("PUBLISHED");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isOne();
    }

    private ConsumerRecord<String, String> readOnlyRecord(String topic) {
        try (var reader = new KafkaConsumer<String, String>(
                Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers(),
                        ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false),
                new StringDeserializer(), new StringDeserializer())) {
            var partitions = reader.partitionsFor(topic, Duration.ofSeconds(10)).stream()
                    .map(info -> new TopicPartition(topic, info.partition())).toList();
            var first = reader.beginningOffsets(partitions, Duration.ofSeconds(10));
            var end = reader.endOffsets(partitions, Duration.ofSeconds(10));
            assertThat(partitions.stream().mapToLong(p -> end.get(p) - first.get(p)).sum()).isOne();
            reader.assign(partitions);
            first.forEach(reader::seek);
            var records = await().atMost(Duration.ofSeconds(20)).until(() -> reader.poll(Duration.ofMillis(300)),
                    batch -> !batch.isEmpty());
            assertThat(records.count()).isOne();
            return records.iterator().next();
        }
    }

    private String message(AccountLifecycleEventPayload payload, int version, String type, String eventId)
            throws Exception {
        String key = Long.toString(payload.accountId());
        var event = OutboxEvent.create(eventId, "IdentityAccount", key, type, "identity", "1.0.0", payload)
                .withAggregateVersion(version);
        return json.writeValueAsString(event);
    }

    private RecordMetadata send(int id, String message) throws Exception {
        return producer.send("erase.commands", Integer.toString(id), message).get(20, TimeUnit.SECONDS)
                .getRecordMetadata();
    }

    private void awaitOffset(Admin admin, RecordMetadata last) {
        var partition = new TopicPartition(last.topic(), last.partition());
        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
            var committed = admin.listConsumerGroupOffsets("user-lifecycle").partitionsToOffsetAndMetadata()
                    .get(5, TimeUnit.SECONDS).get(partition);
            assertThat(committed).isNotNull();
            assertThat(committed.offset()).isEqualTo(last.offset() + 1);
        });
    }

    private void awaitProcessed(String eventId) {
        await().atMost(Duration.ofSeconds(45))
                .untilAsserted(() -> assertThat(sql.queryForObject(
                        "SELECT COUNT(*) FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                        Integer.class, eventId)).isOne());
    }
}
