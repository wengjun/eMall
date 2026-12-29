package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.common.event.OutboxStatus;
import com.emall.common.outbox.OutboxPublisherSupport;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.utils.Utils;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

final class ShardHandoffKafka implements AutoCloseable {
    private static final TopicPartition PARTITION = new TopicPartition("order-cancellations", 0);
    private static final Duration TIMEOUT = Duration.ofSeconds(15);
    private final String bootstrap;
    private final DefaultKafkaProducerFactory<String, String> producers;
    private final List<OutboxPublisherSupport> publishers = new ArrayList<>();

    ShardHandoffKafka(String bootstrap) throws Exception {
        this(bootstrap, 1);
    }

    ShardHandoffKafka(String bootstrap, int partitions) throws Exception {
        this.bootstrap = bootstrap;
        if (partitions > 0) {
            try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrap))) {
                admin.createTopics(List.of(new NewTopic(PARTITION.topic(), partitions, (short) 1))).all().get(20,
                        TimeUnit.SECONDS);
            }
        }
        producers = new DefaultKafkaProducerFactory<>(Map.of("bootstrap.servers", bootstrap, "acks", "all",
                "key.serializer", StringSerializer.class, "value.serializer", StringSerializer.class));
    }

    OutboxPublisherSupport publisher(OutboxRepository repository) {
        var publisher = new OutboxPublisherSupport(repository, new KafkaTemplate<>(producers),
                new ObjectMapper().findAndRegisterModules(), "order", PARTITION.topic(),
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "handoff")) {
        };
        publishers.add(publisher);
        return publisher;
    }

    void crashAfterAck(Path work, DriverManagerDataSource source) throws Exception {
        var args = work.resolve("publisher.args");
        String path = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-cp\n\"" + path.replace('\\', '/') + "\"\n");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                ShardHandoffKafka.class.getName(), bootstrap);
        command.environment().put("CONTRACT_DB_URL", source.getUrl());
        command.environment().put("CONTRACT_DB_USER", source.getUsername());
        command.environment().put("CONTRACT_DB_PASSWORD", source.getPassword());
        var log = work.resolve("publisher.log");
        var child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(75, TimeUnit.SECONDS)).as("Publisher exited").isTrue();
            assertThat(child.exitValue()).as("Publisher log: %s", Files.readString(log)).isEqualTo(73);
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
                assertThat(child.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        var db = new JdbcTemplate(new DriverManagerDataSource(System.getenv("CONTRACT_DB_URL"),
                System.getenv("CONTRACT_DB_USER"), System.getenv("CONTRACT_DB_PASSWORD")));
        var repository = SharedShardBusinessSchemaMySqlIT.outbox(db, outcome -> {
            if (outcome.status() == OutboxStatus.PUBLISHED && outcome.eventId().equals("cancel-201")) {
                Runtime.getRuntime().halt(73);
            }
        });
        try (var kafka = new ShardHandoffKafka(args[0], 0)) {
            kafka.publisher(repository).publishBatch(1);
        }
        throw new AssertionError("Publisher never received the expected acknowledgment");
    }

    KafkaConsumer<String, String> subscribe() {
        var consumer = new KafkaConsumer<>(
                Map.of("bootstrap.servers", bootstrap, "group.id", "inventory", "enable.auto.commit", false,
                        "auto.offset.reset", "earliest", "max.poll.records", 1),
                new StringDeserializer(), new StringDeserializer());
        consumer.subscribe(List.of(PARTITION.topic()));
        return consumer;
    }

    static void split(KafkaConsumer<String, String> first, KafkaConsumer<String, String> second) throws Exception {
        var executor = Executors.newSingleThreadExecutor();
        try {
            var joined = executor.submit(() -> awaitSinglePartition(first));
            awaitSinglePartition(second);
            joined.get(30, TimeUnit.SECONDS);
            assertThat(first.assignment()).doesNotContainAnyElementsOf(second.assignment());
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private static void awaitSinglePartition(KafkaConsumer<String, String> consumer) {
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        do {
            assertThat(consumer.poll(Duration.ofMillis(250)).isEmpty()).isTrue();
        } while (consumer.assignment().size() != 1 && System.nanoTime() < deadline);
        assertThat(consumer.assignment()).hasSize(1);
    }

    static long orderFor(TopicPartition partition, long start) {
        // Select keys for the two partitions without overriding the real publisher's
        // partitioner.
        for (long id = start; id < start + 100; id++) {
            byte[] key = Long.toString(id).getBytes(StandardCharsets.UTF_8);
            if (Utils.toPositive(Utils.murmur2(key)) % 2 == partition.partition()) {
                return id;
            }
        }
        throw new AssertionError("No order key for " + partition);
    }

    static String next(KafkaConsumer<String, String> consumer, long offset, long orderId) {
        return next(consumer, PARTITION, offset, orderId);
    }

    static String next(KafkaConsumer<String, String> consumer, TopicPartition partition, long offset, long orderId) {
        long deadline = System.nanoTime() + TIMEOUT.toNanos();
        do {
            var records = consumer.poll(Duration.ofMillis(250));
            if (!records.isEmpty()) {
                var record = records.iterator().next();
                assertThat(record.topic()).isEqualTo(partition.topic());
                assertThat(record.partition()).isEqualTo(partition.partition());
                assertThat(record.offset()).isEqualTo(offset);
                assertThat(record.key()).isEqualTo(Long.toString(orderId));
                return record.value();
            }
        } while (System.nanoTime() < deadline);
        throw new AssertionError("No order cancellation at offset " + offset);
    }

    static void assertOffsets(KafkaConsumer<String, String> consumer, long committed, long end) {
        assertOffsets(consumer, PARTITION, committed, end);
    }

    static void assertOffsets(KafkaConsumer<String, String> consumer, TopicPartition partition, long committed,
            long end) {
        var partitions = Set.of(partition);
        assertThat(consumer.committed(partitions, TIMEOUT).get(partition).offset()).isEqualTo(committed);
        assertThat(consumer.endOffsets(partitions, TIMEOUT).get(partition)).isEqualTo(end);
    }

    @Override
    public void close() {
        publishers.forEach(OutboxPublisherSupport::close);
        producers.destroy();
    }
}
