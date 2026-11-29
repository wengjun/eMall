package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.DockerIntegrationSupport;
import com.emall.testsupport.LocalKafka;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.testcontainers.kafka.ConfluentKafkaContainer;

class PaymentEventConsumerMySqlIT extends PaymentConsumerTransactionContract {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);

    @Override
    protected DataSource dataSource() {
        return MYSQL.dataSource();
    }

    @ParameterizedTest(name = "lost consumer, commit durable = {0}")
    @ValueSource(booleans = {false, true})
    void abruptExitAndRedeliveryOnEitherSideOfCommit(boolean committed, @TempDir Path temp) throws Exception {
        String payload = message();
        Files.writeString(temp.resolve("event.json"), payload);
        loseConsumerAtCheckpoint(temp, committed);
        verifyStateAfterCrash(committed);
        replacementConsumer().onPaymentEvent(payload);
        replacementConsumer().onPaymentEvent(payload);
        verifyCompensationResult();
    }

    static boolean kafkaAvailable() {
        return nativeKafkaSelected() || DockerIntegrationSupport.isDockerAvailable();
    }

    private static boolean nativeKafkaSelected() {
        return !Boolean.getBoolean("emall.integration.require-docker")
                && !System.getProperty("emall.kafka.home", "").isBlank();
    }

    @EnabledIf("kafkaAvailable")
    @ParameterizedTest(name = "Kafka group takeover, MySQL commit durable = {0}")
    @ValueSource(booleans = {false, true})
    void brokerRedeliversAfterAbruptExit(boolean committed, @TempDir Path temp) throws Exception {
        if (nativeKafkaSelected()) {
            try (var broker = new LocalKafka(Path.of(System.getProperty("emall.kafka.home")),
                    work.resolve("broker-" + committed))) {
                broker.start();
                verifyBrokerTakeover(broker.bootstrapServers(), committed, temp);
            }
        } else {
            try (var broker = new ConfluentKafkaContainer("confluentinc/cp-kafka:7.7.1")) {
                broker.start();
                verifyBrokerTakeover(broker.getBootstrapServers(), committed, temp);
            }
        }
    }

    private void verifyBrokerTakeover(String bootstrap, boolean committed, Path temp) throws Exception {
        String payload = message();
        String topic = "payment-contract";
        String group = "order-payment-contract";
        var partition = new TopicPartition(topic, 0);
        Map<String, Object> connection =
                Map.of("bootstrap.servers", bootstrap, "request.timeout.ms", 5000, "default.api.timeout.ms", 10000);
        try (var admin = Admin.create(connection);
                var producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap, "acks", "all"),
                        new StringSerializer(), new StringSerializer())) {
            admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(15, TimeUnit.SECONDS);
            var payment = new ProducerRecord<>(topic, "80001", payload);
            assertThat(producer.send(payment).get(15, TimeUnit.SECONDS).offset()).isZero();
            loseConsumerAtCheckpoint(temp, committed, bootstrap, topic, group);
            verifyStateAfterCrash(committed);
            assertThat(nextOffset(admin, group, partition)).as("No acknowledgement before listener return").isZero();

            assertThat(producer.send(payment).get(15, TimeUnit.SECONDS).offset()).isOne();
            var target = replacementConsumer();
            var offsets = new ArrayList<Long>();
            var observed = new CompletableFuture<List<Long>>();
            try (var listener = PaymentBrokerListener.start(bootstrap, topic, group, record -> {
                try {
                    assertThat(record.key()).isEqualTo("80001");
                    assertThat(record.value()).isEqualTo(payload);
                    target.onPaymentEvent(record.value());
                    offsets.add(record.offset());
                    if (offsets.size() == 2) {
                        observed.complete(List.copyOf(offsets));
                    }
                } catch (Throwable failure) {
                    observed.completeExceptionally(failure);
                    throw new IllegalStateException(failure);
                }
            })) {
                assertThat(observed.get(60, TimeUnit.SECONDS)).containsExactly(0L, 1L);
                long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
                while (nextOffset(admin, group, partition) < 2 && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertThat(nextOffset(admin, group, partition)).as("Replacement committed both records").isEqualTo(2);
            }
            verifyCompensationResult();
        }
    }

    private long nextOffset(Admin admin, String group, TopicPartition partition) throws Exception {
        var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
        var next = offsets.get(partition);
        return next == null ? 0 : next.offset();
    }

    private void loseConsumerAtCheckpoint(Path temp, boolean committed, String... broker) throws Exception {
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Path args = temp.resolve("classpath.args");
        Files.writeString(args, "-cp\n\"" + classpath.replace('\\', '/') + "\"\n");
        var arguments = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + args, PaymentConsumerProcess.class.getName(), temp.toString(), String.valueOf(committed)));
        arguments.addAll(List.of(broker));
        var command = new ProcessBuilder(arguments);
        var db = MYSQL.dataSource();
        command.environment().put("CONTRACT_DB_URL", db.getUrl());
        command.environment().put("CONTRACT_DB_USER", db.getUsername());
        command.environment().put("CONTRACT_DB_PASSWORD", db.getPassword());
        Path log = temp.resolve("child.log");
        var child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            Path reached = temp.resolve("reached");
            while (child.isAlive() && !Files.exists(reached) && System.nanoTime() < deadline) {
                Thread.sleep(20);
            }
            assertThat(Files.exists(reached) && child.isAlive()).as("Commit checkpoint: %s", Files.readString(log))
                    .isTrue();
        } finally {
            child.destroyForcibly();
            assertThat(child.waitFor(15, TimeUnit.SECONDS)).as("Consumer process exited").isTrue();
        }
    }
}
