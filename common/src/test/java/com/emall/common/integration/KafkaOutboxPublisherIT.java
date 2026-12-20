package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import com.emall.common.event.ProductChangedEventPayload;
import com.emall.common.outbox.InMemoryOutboxRepositorySupport;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.outbox.OutboxPublisherSupport;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.testsupport.KafkaContractBroker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

@EnabledIf(KafkaContractBroker.CONDITION)
class KafkaOutboxPublisherIT {
    private static final String TOPIC = "emall.outbox.it";
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().findAndRegisterModules();

    @Test
    void shouldPublishOutboxEventToKafkaAndMarkItPublished(@TempDir Path work) throws Exception {
        KafkaContractBroker.run(work.resolve("broker"), this::publish);
    }

    private void publish(String broker) throws Exception {
        try (var admin = Admin.create(Map.of("bootstrap.servers", broker))) {
            admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(30, TimeUnit.SECONDS);
        }
        TestOutboxRepository outboxRepository = new TestOutboxRepository();
        ProductChangedEventPayload payload = new ProductChangedEventPayload(30001L, 3000L, "Phone", "mobile",
                new BigDecimal("3999.00"), "ON_SALE", true, Instant.parse("2026-07-15T00:00:00Z"));
        OutboxEvent event = OutboxEvent.create("event-001", "Product", "30001", EventTypes.PRODUCT_CHANGED, "product",
                "1.0.0", payload);
        var saved = outboxRepository.save(event);
        assertThat(outboxRepository.save(event)).isEqualTo(saved);
        assertThatThrownBy(() -> outboxRepository.save(event.withAggregateVersion(9))).hasMessageContaining("event ID");
        var factory = producerFactory(broker);
        var kafkaTemplate = new KafkaTemplate<>(factory);
        try {
            TestOutboxPublisher publisher = new TestOutboxPublisher(outboxRepository, kafkaTemplate);

            int published = publisher.publishBatch(10);
            assertThat(published).isEqualTo(1);
            assertThat(outboxRepository.event("event-001").status()).isEqualTo(OutboxStatus.PUBLISHED);

            assertThat(outboxRepository.save(event).status()).isEqualTo(OutboxStatus.PUBLISHED);
            assertThat(publisher.publishBatch(10)).isZero();
            JsonNode message = consumeOneMessage(broker);

            assertThat(message.path("eventId").asText()).isEqualTo("event-001");
            assertThat(message.path("eventType").asText()).isEqualTo(EventTypes.PRODUCT_CHANGED);
            assertThat(message.path("aggregateId").asText()).isEqualTo("30001");
            assertThat(message.path("schemaVersion").asInt()).isEqualTo(2);
            assertThat(message.path("aggregateVersion").asLong()).isOne();
            assertThat(message.path("producer").asText()).isEqualTo("product");
        } finally {
            kafkaTemplate.destroy();
            factory.destroy();
        }
    }

    private DefaultKafkaProducerFactory<String, String> producerFactory(String broker) {
        Map<String, Object> properties =
                Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, broker, ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG,
                        StringSerializer.class, ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        return new DefaultKafkaProducerFactory<>(properties);
    }

    private JsonNode consumeOneMessage(String broker) throws Exception {
        Properties properties = new Properties();
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, broker);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, "emall-outbox-it");
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        properties.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        properties.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class.getName());
        try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(properties)) {
            consumer.subscribe(List.of(TOPIC));
            Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
            while (Instant.now().isBefore(deadline)) {
                ConsumerRecords<String, String> records = consumer.poll(Duration.ofMillis(500));
                if (!records.isEmpty()) {
                    assertThat(consumer.endOffsets(consumer.assignment()).values()).containsExactly(1L);
                    return OBJECT_MAPPER.readTree(records.iterator().next().value());
                }
            }
            throw new AssertionError("No Kafka outbox message was consumed before timeout.");
        }
    }

    private static final class TestOutboxPublisher extends OutboxPublisherSupport {
        private TestOutboxPublisher(OutboxRepository outboxRepository, KafkaTemplate<String, String> kafkaTemplate) {
            super(outboxRepository, kafkaTemplate, OBJECT_MAPPER, "outbox-it", TOPIC,
                    new InMemoryDistributedTaskLock(Clock.systemUTC(), "outbox-it"));
        }
    }

    private static final class TestOutboxRepository extends InMemoryOutboxRepositorySupport {
        private OutboxEvent event(String eventId) {
            return findEvent(eventId);
        }
    }
}
