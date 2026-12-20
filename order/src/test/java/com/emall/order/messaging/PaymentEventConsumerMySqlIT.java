package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.order.CommitCrash;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.LocalKafka;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.UnknownTopicOrPartitionException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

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

    @EnabledIf(KafkaContractBroker.CONDITION)
    @ParameterizedTest(name = "Kafka group takeover, MySQL commit durable = {0}")
    @ValueSource(booleans = {false, true})
    void brokerRedeliversAfterAbruptExit(boolean committed, @TempDir Path temp) throws Exception {
        KafkaContractBroker.run(work.resolve("broker-" + committed),
                url -> verifyBrokerTakeover(url, committed, temp, List.of()));
    }

    @Test
    @EnabledIfSystemProperty(named = "emall.kafka.home", matches = ".+")
    @DisabledIfSystemProperty(named = "emall.integration.require-docker", matches = "true")
    void losesPartitionLeaderAfterPaymentCommitBeforeOffsetCommit(@TempDir Path temp) throws Exception {
        var home = Path.of(System.getProperty("emall.kafka.home"));
        try (var first = new LocalKafka(home, temp.resolve("node-1"));
                var second = new LocalKafka(home, temp.resolve("node-2"));
                var third = new LocalKafka(home, temp.resolve("node-3"))) {
            var brokers = List.of(first, second, third);
            verifyBrokerTakeover(LocalKafka.startCluster(brokers), true, temp, brokers);
        }
    }

    private void verifyBrokerTakeover(String bootstrap, boolean committed, Path temp, List<LocalKafka> brokers)
            throws Exception {
        String payload = message();
        String topic = "payment-contract";
        String group = "order-payment-contract";
        var partition = new TopicPartition(topic, 0);
        Map<String, Object> connection =
                Map.of("bootstrap.servers", bootstrap, "request.timeout.ms", 5000, "default.api.timeout.ms", 10000);
        try (var admin = Admin.create(connection);
                var producer = new KafkaProducer<>(Map.of("bootstrap.servers", bootstrap, "acks", "all"),
                        new StringSerializer(), new StringSerializer())) {
            short replicas = (short) Math.max(1, brokers.size());
            admin.createTopics(List.of(new NewTopic(topic, 1, replicas))).all().get(30, TimeUnit.SECONDS);
            int initial = brokers.isEmpty() ? -1 : awaitLeader(admin, topic, replicas, -1);
            var payment = new ProducerRecord<>(topic, "80001", payload);
            assertThat(producer.send(payment).get(15, TimeUnit.SECONDS).offset()).isZero();
            loseConsumerAtCheckpoint(temp, committed, bootstrap, topic, group);
            verifyStateAfterCrash(committed);
            assertThat(nextOffset(admin, group, partition)).as("No acknowledgement before listener return").isZero();

            if (!brokers.isEmpty()) {
                brokers.get(initial - 1).crash();
                assertThat(awaitLeader(admin, topic, replicas - 1, initial)).isNotEqualTo(initial);
            }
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

    private int awaitLeader(Admin admin, String topic, int replicas, int previous) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (System.nanoTime() < deadline) {
            try {
                var metadata = admin.describeTopics(List.of(topic)).allTopicNames().get(15, TimeUnit.SECONDS);
                var partition = metadata.get(topic).partitions().get(0);
                var leader = partition.leader();
                boolean elected = leader != null && leader.id() > 0 && leader.id() != previous;
                if (elected && partition.isr().size() == replicas) {
                    return leader.id();
                }
            } catch (ExecutionException failure) {
                // A broker may not have applied the controller's topic creation record yet.
                if (!(failure.getCause() instanceof UnknownTopicOrPartitionException)) {
                    throw failure;
                }
            }
            Thread.sleep(200);
        }
        throw new AssertionError("No elected leader with " + replicas + " in-sync replicas");
    }

    private long nextOffset(Admin admin, String group, TopicPartition partition) throws Exception {
        var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get(10, TimeUnit.SECONDS);
        var next = offsets.get(partition);
        return next == null ? 0 : next.offset();
    }

    private void loseConsumerAtCheckpoint(Path temp, boolean committed, String... broker) throws Exception {
        CommitCrash.interrupt(PaymentConsumerProcess.class, MYSQL.dataSource(), temp, committed, broker);
    }
}
