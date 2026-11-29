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
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

@Testcontainers
@EnabledIf("dockerIsAvailable")
@SpringBootTest(properties = {"emall.storage=jdbc", "spring.flyway.enabled=true", "emall.user.release-delay=PT1H",
        "emall.events.outbox-publish-delay=PT1H", "emall.events.identity-topic=erase.commands",
        "emall.events.user-profile-topic=erase.receipts"})
class DeletionBrokerIT {
    @Container
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withDatabaseName("emall_user");
    @Container
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("confluentinc/cp-kafka:7.7.1"));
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

    static boolean dockerIsAvailable() {
        return DockerIntegrationSupport.isDockerAvailable();
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", MYSQL::getJdbcUrl);
        properties.add("spring.datasource.username", MYSQL::getUsername);
        properties.add("spring.datasource.password", MYSQL::getPassword);
        properties.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
    }

    @Test
    void projectsDuplicateCommandsFromKafkaBeforePublishingACommittedDeletionReceipt() throws Exception {
        String mobile = "15500007961";
        int id = 7961;
        var payload = new AccountLifecycleEventPayload(id, mobile, "test",
                ShardRouteIndex.lookupHash("identity-binding-v1:" + mobile), "DELETION_PENDING", "test");
        routes.bindUnique("user-mobile", mobile, id);
        send(payload, 1, EventTypes.ACCOUNT_DELETION_REQUESTED);
        send(payload, 1, EventTypes.ACCOUNT_DELETION_REQUESTED);
        send(payload, 2, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED);
        awaitProcessed(2);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isZero();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(id);
        releases.recover();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).isEmpty();
        send(payload, 3, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED);
        send(payload, 3, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED);
        awaitProcessed(3);
        assertThat(publisher.publishBatch(10)).isOne();
        try (var reader =
                new KafkaConsumer<String, String>(
                        Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, KAFKA.getBootstrapServers(),
                                ConsumerConfig.GROUP_ID_CONFIG, "receipt-audit",
                                ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest"),
                        new StringDeserializer(), new StringDeserializer())) {
            reader.subscribe(List.of("erase.receipts"));
            await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> {
                var records = reader.poll(Duration.ofMillis(300));
                assertThat(records.count()).isOne();
                var record = records.iterator().next();
                var event = json.readValue(record.value(), OutboxEvent.class);
                assertThat(record.key()).isEqualTo(Integer.toString(id));
                assertThat(event.eventType()).isEqualTo(EventTypes.USER_PROFILE_DELETION_COMPLETED);
                var receipt = UserProfileLifecycleEventPayload.from(event);
                assertThat(event.schemaVersion()).isEqualTo(3);
                assertThat(receipt.bindingReleaseConfirmed()).isTrue();
                assertThat(receipt.bindingHash()).isEqualTo(payload.bindingHash());
                assertThat(receipt.identityEventVersion()).isEqualTo(3);
                assertThat(sql.queryForObject("SELECT status FROM outbox_event WHERE event_id=?", String.class,
                        event.eventId())).isEqualTo("PUBLISHED");
            });
        }
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isOne();
    }

    private void send(AccountLifecycleEventPayload payload, int version, String type) throws Exception {
        String key = Long.toString(payload.accountId());
        var event = OutboxEvent
                .create("broker-erase-" + version, "IdentityAccount", key, type, "identity", "1.0.0", payload)
                .withAggregateVersion(version);
        producer.send("erase.commands", key, json.writeValueAsString(event)).get(20, TimeUnit.SECONDS);
    }

    private void awaitProcessed(int version) {
        await().atMost(Duration.ofSeconds(45))
                .untilAsserted(() -> assertThat(sql.queryForObject(
                        "SELECT COUNT(*) FROM processed_message WHERE message_id=? AND status='PROCESSED'",
                        Integer.class, "broker-erase-" + version)).isOne());
    }
}
