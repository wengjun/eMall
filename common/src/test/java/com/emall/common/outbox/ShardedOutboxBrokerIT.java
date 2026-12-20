package com.emall.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.ProductChangedEventPayload;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.sharding.DefaultShardRoutingOperations;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

@EnabledIf(KafkaContractBroker.CONDITION)
class ShardedOutboxBrokerIT {
    private static final String TABLE = "outbox_event";
    private static final String TOPIC = "sharded-outbox";
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Test
    void lockedReceiptRowDoesNotBlockAcknowledgmentsOnTheSharedKafkaProducer() throws Exception {
        var db = MYSQL.dataSource();
        Flyway.configure().dataSource(db).locations("filesystem:../order/src/main/resources/db/migration").load()
                .migrate();
        String topic = "outbox-receipt-lock";
        KafkaContractBroker.run(work.resolve("receipt-lock-broker"), bootstrap -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrap))) {
                admin.createTopics(List.of(new NewTopic(topic, 1, (short) 1))).all().get(20, TimeUnit.SECONDS);
            }
            var producers = new DefaultKafkaProducerFactory<String, String>(
                    Map.of("bootstrap.servers", bootstrap, "acks", "all", "linger.ms", 150, "key.serializer",
                            StringSerializer.class, "value.serializer", StringSerializer.class));
            var kafka = new KafkaTemplate<>(producers);
            var worker = Executors.newSingleThreadExecutor();
            try (var blocker = db.getConnection()) {
                blocker.setAutoCommit(false);
                var locking = new JdbcTemplate(new SingleConnectionDataSource(blocker, true));
                var held = new CountDownLatch(1);
                var repository = repository(db, outcome -> {
                    assertThat(locking.queryForObject("SELECT status FROM outbox_event WHERE event_id=? FOR UPDATE",
                            String.class, outcome.eventId())).isEqualTo("PROCESSING");
                    held.countDown();
                });
                var candidate = event(4);
                assertThatThrownBy(() -> repository.save(candidate.withAggregateVersion(1)))
                        .isInstanceOf(IllegalArgumentException.class);
                var saved = repository.save(candidate);
                assertThat(saved.aggregateVersion()).isOne();
                assertThat(repository.save(saved).aggregateVersion()).isOne();
                String eventId = saved.eventId();
                var publisher = new OutboxPublisherSupport(repository, kafka, json, "product", topic,
                        new InMemoryDistributedTaskLock(Clock.systemUTC(), "test")) {
                };
                var batch = worker.submit(() -> publisher.publishBatch(1));
                try {
                    assertThat(held.await(15, TimeUnit.SECONDS)).isTrue();
                    var probe = kafka.send(topic, "probe", "independent record").get(5, TimeUnit.SECONDS);
                    assertThat(probe.getRecordMetadata().offset()).isEqualTo(1);
                    assertThat(batch.isDone()).isFalse();
                    assertThat(status(db, eventId)).isEqualTo("PROCESSING");
                } finally {
                    blocker.rollback();
                    publisher.close();
                }
                assertThat(batch.get(10, TimeUnit.SECONDS)).isOne();
                assertThat(status(db, eventId)).isEqualTo("PUBLISHED");
            } finally {
                worker.shutdownNow();
                producers.destroy();
            }
        });
    }

    private String status(DataSource db, String id) {
        return new JdbcTemplate(db).queryForObject("SELECT status FROM outbox_event WHERE event_id=?", String.class,
                id);
    }

    @Test
    void acknowledgesHealthyClaimsAndRetriesFailedWorkOnItsOwnPhysicalShard() throws Exception {
        var db = MYSQL.dataSource();
        Flyway.configure().dataSource(db).locations("filesystem:../order/src/main/resources/db/migration").load()
                .migrate();
        var sql = new JdbcTemplate(db);
        var config = new ShardRoutingProperties();
        config.setEnabled(true);
        config.setVirtualShardCount(16);
        config.setTables(Map.of(TABLE, new ShardRoutingProperties.TableRule("test_outbox", 16)));
        var routing = new DefaultShardRoutingOperations(config);
        var repository = repository(db);
        for (int i = 0; i < 16; i++) {
            sql.execute("CREATE TABLE " + String.format(Locale.ROOT, "test_outbox_%02d", i) + " LIKE outbox_event");
        }
        for (int shard : List.of(0, 7, 9)) {
            routing.execute(TABLE, shard, () -> repository.save(event(shard)));
        }
        routing.execute(TABLE, 9, () -> {
            var claimed = repository.claimPublishable("seed-failure", Instant.now(), Duration.ofSeconds(30), 1);
            assertThat(claimed).hasSize(1);
            return repository.finishClaim("seed-failure",
                    claimed.get(0).failed(Instant.now().plusSeconds(3600), "CHANNEL_UNAVAILABLE", "test failure"));
        });
        assertThat(sql.queryForObject("SELECT status FROM test_outbox_09", String.class)).isEqualTo("FAILED");
        sql.execute("RENAME TABLE test_outbox_07 TO test_outbox_unavailable");
        KafkaContractBroker.run(work.resolve("broker"), bootstrap -> {
            try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrap))) {
                admin.createTopics(List.of(new NewTopic(TOPIC, 1, (short) 1))).all().get(20, TimeUnit.SECONDS);
            }
            var producers = new DefaultKafkaProducerFactory<String, String>(
                    Map.of("bootstrap.servers", bootstrap, "acks", "all", "key.serializer", StringSerializer.class,
                            "value.serializer", StringSerializer.class));
            var kafka = new KafkaTemplate<>(producers);
            try {
                var publisher = new OutboxPublisherSupport(repository, kafka, json, "product", TOPIC,
                        new InMemoryDistributedTaskLock(Clock.systemUTC(), "test"), BusinessMetrics.noop(), routing,
                        TABLE) {
                };
                assertThatThrownBy(() -> publisher.publishBatch(16)).isInstanceOf(DataAccessException.class);
                assertThat(sql.queryForObject("SELECT status FROM test_outbox_00", String.class))
                        .isEqualTo("PUBLISHED");
                assertThat(publisher.retryFailedNow(16)).isOne();
                assertThat(sql.queryForObject("SELECT status FROM test_outbox_09", String.class))
                        .isEqualTo("PUBLISHED");
                sql.execute("RENAME TABLE test_outbox_unavailable TO test_outbox_07");
                assertThat(publisher.publishBatch(16)).isOne();
                assertThat(sql.queryForObject("SELECT status FROM test_outbox_07", String.class))
                        .isEqualTo("PUBLISHED");
                verifyBrokerRecords(bootstrap);
            } finally {
                producers.destroy();
            }
        });
    }

    private void verifyBrokerRecords(String bootstrap) throws Exception {
        var partition = new TopicPartition(TOPIC, 0);
        try (var consumer = new KafkaConsumer<>(Map.of("bootstrap.servers", bootstrap, "enable.auto.commit", false),
                new StringDeserializer(), new StringDeserializer())) {
            consumer.assign(List.of(partition));
            consumer.seek(partition, 0);
            assertThat(consumer.endOffsets(List.of(partition), Duration.ofSeconds(10)).get(partition)).isEqualTo(3L);
            var receipts = new ArrayList<String>();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (receipts.size() < 3 && System.nanoTime() < deadline) {
                for (var received : consumer.poll(Duration.ofMillis(200))) {
                    receipts.add(received.offset() + ":" + received.key() + ":"
                            + json.readTree(received.value()).required("eventId").asText());
                }
            }
            assertThat(receipts).containsExactly("0:61000:shard-0", "1:61009:shard-9", "2:61007:shard-7");
        }
    }

    private OutboxRepository repository(DataSource db) throws Exception {
        return repository(db, ignored -> {
        });
    }

    private OutboxRepository repository(DataSource db, Consumer<OutboxEvent> beforeFinish) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.addMapper(OutboxEventMapper.class);
        var plugin = new MybatisPlusInterceptor();
        plugin.addInnerInterceptor(new ShardRoutingAutoConfiguration().shardDynamicTableNameInnerInterceptor());
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(configuration);
        factory.setPlugins(plugin);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OutboxEventMapper.class);
        return new MybatisPlusOutboxRepositorySupport(mapper, json) {
            @Override
            public boolean finishClaim(String token, OutboxEvent outcome) {
                beforeFinish.accept(outcome);
                return super.finishClaim(token, outcome);
            }
        };
    }

    private OutboxEvent event(int shard) {
        long sku = 61000L + shard;
        var payload = new ProductChangedEventPayload(sku, 3000, "Phone", "mobile", BigDecimal.TEN, "ON_SALE", true,
                Instant.now());
        return OutboxEvent.create("shard-" + shard, "Product", Long.toString(sku), EventTypes.PRODUCT_CHANGED,
                "product", "1.0.0", payload);
    }
}
