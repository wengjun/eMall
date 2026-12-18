package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.MessagingAutoConfiguration;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;
import org.springframework.kafka.support.ProducerListener;

final class DeadLetterRetryContract {
    private static final String GROUP = "receipt-recovery";
    private static final String SOURCE = "orders";
    private static final String DLT = SOURCE + ".dlt";
    private static final TopicPartition INPUT = new TopicPartition(SOURCE, 0);
    private static final TopicPartition OUTPUT = new TopicPartition(DLT, 0);
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final AtomicInteger deliveries = new AtomicInteger();
    private final AtomicInteger attempts = new AtomicInteger();
    private final AtomicReference<Exception> rejected = new AtomicReference<>();
    private final CountDownLatch redelivery = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final CountDownLatch healthy = new CountDownLatch(1);

    void verify(String broker, MessageConsumerTemplate template, Runnable checkDead) throws Exception {
        Map<String, Object> consumer = Map.of("bootstrap.servers", broker, "group.id", GROUP, "enable.auto.commit",
                false, "auto.offset.reset", "earliest", "key.deserializer", StringDeserializer.class,
                "value.deserializer", StringDeserializer.class);
        var factory = new DefaultKafkaProducerFactory<Object, Object>(Map.of("bootstrap.servers", broker,
                "key.serializer", StringSerializer.class, "value.serializer", StringSerializer.class, "acks", "all"));
        var publisher = new KafkaTemplate<>(factory);
        publisher.setProducerListener(new ProducerListener<>() {
            @Override
            public void onError(ProducerRecord<Object, Object> record, RecordMetadata metadata, Exception failure) {
                if (DLT.equals(record.topic())) {
                    rejected.compareAndSet(null, failure);
                }
            }
        });
        try (var admin = Admin.create(Map.of("bootstrap.servers", broker));
                var inspection = new KafkaConsumer<String, String>(consumer);
                var context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("kafkaTemplate", publisher);
            context.register(MessagingAutoConfiguration.class);
            context.refresh();
            admin.createTopics(List.of(new NewTopic(SOURCE, 1, (short) 1),
                    new NewTopic(DLT, 1, (short) 1).configs(Map.of("max.message.bytes", "256")))).all()
                    .get(30, TimeUnit.SECONDS);
            inspection.assign(List.of(INPUT));
            inspection.commitSync(Map.of(INPUT, new OffsetAndMetadata(0)));
            String poison = message("dlt-poison", 41L);
            publisher.send(SOURCE, "41", poison).get(30, TimeUnit.SECONDS);
            publisher.send(SOURCE, "42", message("dlt-healthy", 42L)).get(30, TimeUnit.SECONDS);
            var props = new ContainerProperties(SOURCE);
            props.setAckMode(ContainerProperties.AckMode.BATCH);
            props.setMessageListener((MessageListener<String, String>) record -> handle(record, template));
            var listener = new KafkaMessageListenerContainer<>(
                    new DefaultKafkaConsumerFactory<String, String>(consumer), props);
            listener.setCommonErrorHandler(context.getBean(CommonErrorHandler.class));
            listener.start();
            try {
                assertThat(redelivery.await(45, TimeUnit.SECONDS)).as("poison message redelivered").isTrue();
                assertThat(rejected.get()).isInstanceOf(RecordTooLargeException.class);
                assertThat(committed(admin)).isZero();
                assertThat(inspection.endOffsets(List.of(OUTPUT)).get(OUTPUT)).isZero();
                assertThat(healthy.getCount()).isOne();
                checkDead.run();
                var topic = new ConfigResource(ConfigResource.Type.TOPIC, DLT);
                var increase =
                        new AlterConfigOp(new ConfigEntry("max.message.bytes", "1048576"), AlterConfigOp.OpType.SET);
                admin.incrementalAlterConfigs(Map.of(topic, List.of(increase))).all().get(20, TimeUnit.SECONDS);
                resume.countDown();
                assertThat(healthy.await(45, TimeUnit.SECONDS)).as("following message consumed").isTrue();
                long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                while (committed(admin) < 2 && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertThat(committed(admin)).isEqualTo(2);
                assertThat(attempts.get()).isOne();
                checkDead.run();
                inspection.assign(List.of(OUTPUT));
                inspection.seek(OUTPUT, 0L);
                assertThat(inspection.poll(Duration.ofSeconds(10)).records(OUTPUT)).singleElement()
                        .satisfies(record -> {
                            assertThat(record.key()).isEqualTo("41");
                            assertThat(record.value()).isEqualTo(poison);
                        });
                assertThat(inspection.endOffsets(List.of(OUTPUT)).get(OUTPUT)).isOne();
            } finally {
                resume.countDown();
                listener.stop();
            }
        } finally {
            publisher.destroy();
            factory.destroy();
        }
    }

    private void handle(ConsumerRecord<String, String> record, MessageConsumerTemplate template) {
        try {
            if (record.offset() == 0 && deliveries.incrementAndGet() > 1) {
                redelivery.countDown();
                if (!resume.await(60, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("DLT publishing was not restored");
                }
            }
            template.consume(record.value(), EventTypes.ORDER_PAID, event -> {
                if ("dlt-poison".equals(event.eventId())) {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("injected handler failure");
                }
                healthy.countDown();
            });
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private String message(String id, long orderId) throws JsonProcessingException {
        return json.writeValueAsString(OutboxEvent.create(id, "Order", Long.toString(orderId), EventTypes.ORDER_PAID,
                Map.of("orderId", orderId)));
    }

    private long committed(Admin admin) throws Exception {
        return admin.listConsumerGroupOffsets(GROUP).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS)
                .get(INPUT).offset();
    }
}
