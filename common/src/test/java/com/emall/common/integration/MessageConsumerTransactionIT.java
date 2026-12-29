package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.messaging.ConsumerExecutionResult;
import com.emall.common.messaging.DeadMessageException;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.MessageReceiptKey;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

class MessageConsumerTransactionIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    private static JdbcTemplate jdbcTemplate;
    private static ProcessedMessageRecordMapper mapper;
    private static MybatisPlusProcessedMessageRepositorySupport receipts;

    @BeforeAll
    static void startDatabase() throws Exception {
        jdbcTemplate = new JdbcTemplate(MYSQL.dataSource());
        jdbcTemplate.execute("""
                CREATE TABLE processed_message (
                    message_id VARCHAR(128) PRIMARY KEY,
                    shard_owner BIGINT NULL,
                    processed_at TIMESTAMP(6) NOT NULL,
                    status VARCHAR(32) NOT NULL,
                    retry_count INT NOT NULL,
                    last_error_code VARCHAR(128),
                    last_error VARCHAR(512),
                    updated_at TIMESTAMP(6) NOT NULL,
                    dead_at TIMESTAMP(6)
                )
                """);
        jdbcTemplate.execute("CREATE TABLE message_side_effect (event_id VARCHAR(128) PRIMARY KEY)");
        var cfg = new MybatisConfiguration();
        cfg.addMapper(ProcessedMessageRecordMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(MYSQL.dataSource());
        factory.setConfiguration(cfg);
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(ProcessedMessageRecordMapper.class);
        receipts = new MybatisPlusProcessedMessageRepositorySupport(mapper) {
        };
    }

    @Test
    void checksOwnersOnFailureReclaimsAndDoesNotReassignHistoricalReceipts() {
        var correct = new MessageReceiptKey("failed-owner", 11L);
        var foreign = new MessageReceiptKey("failed-owner", 10L);
        assertThat(receipts.markFailed(correct, "failure", "failed")).isOne();
        assertThatThrownBy(() -> receipts.markProcessing(foreign))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        assertThatThrownBy(() -> receipts.markFailed(foreign, "late", "other"))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        receipts.markDead(foreign, "late", "other");
        assertThat(status(correct.messageId())).isEqualTo("FAILED:1");
        assertThat(receipts.markProcessing(correct)).isTrue();
        assertThatThrownBy(() -> receipts.markProcessed(foreign)).isInstanceOf(IllegalStateException.class);
        assertThat(receipts.markFailed(correct, "again", "failed")).isEqualTo(2);
        receipts.markDead(correct, "terminal", "dead");
        assertThatThrownBy(() -> receipts.markProcessing(foreign))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        assertThatThrownBy(() -> receipts.markProcessing(correct)).isInstanceOf(DeadMessageException.class);
        assertThat(status(correct.messageId())).isEqualTo("DEAD:2");

        assertThat(receipts.markFailed("historical", "old", "failed")).isOne();
        var retry = new MessageReceiptKey("historical", 11L);
        assertThat(receipts.markProcessing(retry)).isTrue();
        receipts.markProcessed(retry);
        assertThat(status("historical")).isEqualTo("PROCESSED:1");
        assertThat(mapper.selectById("historical").getShardOwner()).isNull();
    }

    @Test
    void commitsFailureAndDeadStateWhileRollingBackBusinessSideEffects() throws Exception {
        MessageConsumerTemplate template = new MessageConsumerTemplate(new ObjectMapper().findAndRegisterModules(),
                receipts, BusinessMetrics.noop(), 2, "transaction-it",
                new DataSourceTransactionManager(MYSQL.dataSource()));
        String message = new ObjectMapper().findAndRegisterModules().writeValueAsString(OutboxEvent
                .create("event-transaction-1", "Order", "1001", EventTypes.ORDER_PAID, Map.of("orderId", 1001L)));

        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, this::writeThenFail))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sideEffects("event-transaction-1")).isZero();
        assertThat(status()).isEqualTo("FAILED:1");

        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, this::writeThenFail))
                .isInstanceOf(DeadMessageException.class);
        assertThat(sideEffects("event-transaction-1")).isZero();
        assertThat(status()).isEqualTo("DEAD:2");
        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, ignored -> {
            throw new AssertionError("must not repeat side effects");
        })).isInstanceOf(DeadMessageException.class);
        assertThat(status()).isEqualTo("DEAD:2");
        receipts.markFailed("event-transaction-1", "late", "previous failure");
        assertThatThrownBy(() -> receipts.markProcessed("event-transaction-1"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(status()).isEqualTo("DEAD:2");
    }

    @Test
    @EnabledIf(KafkaContractBroker.CONDITION)
    void failedDeadLetterSendDoesNotAdvanceTheConsumerOffsetOrReplayTheBusinessHandler() throws Exception {
        var template = new MessageConsumerTemplate(new ObjectMapper().findAndRegisterModules(), receipts,
                BusinessMetrics.noop(), 1, "receipt-recovery", new DataSourceTransactionManager(MYSQL.dataSource()));
        KafkaContractBroker.run(work.resolve("broker"), broker -> new DeadLetterRetryContract().verify(broker, template,
                () -> assertThat(status("dlt-poison")).isEqualTo("DEAD:1")));
        assertThat(status("dlt-healthy")).isEqualTo("PROCESSED:0");
    }

    @Test
    void failureRecordingCannotReopenAConcurrentlyCommittedReceipt() throws Exception {
        var rolledBack = new CompletableFuture<Void>();
        var resume = new CompletableFuture<Void>();
        var delayed = new MybatisPlusProcessedMessageRepositorySupport(mapper) {
            @Override
            public int markFailed(MessageReceiptKey key, String errorCode, String lastError) {
                // Pause between the business rollback and the first write in the failure
                // transaction.
                rolledBack.complete(null);
                resume.orTimeout(30, TimeUnit.SECONDS).join();
                return super.markFailed(key, errorCode, lastError);
            }
        };
        var manager = new DataSourceTransactionManager(MYSQL.dataSource());
        var json = new ObjectMapper().findAndRegisterModules();
        var first = new MessageConsumerTemplate(json, delayed, BusinessMetrics.noop(), 1, "race", manager);
        var second = new MessageConsumerTemplate(json, receipts, BusinessMetrics.noop(), 1, "race", manager);
        var message = OutboxEvent.create("winner", "Order", "1002", EventTypes.ORDER_PAID, Map.of("orderId", 1002L));
        var executor = Executors.newSingleThreadExecutor();
        try {
            var failure = executor.submit(() -> first.consume(message, EventTypes.ORDER_PAID, this::writeThenFail));
            rolledBack.get(30, TimeUnit.SECONDS);
            assertThat(second.consume(message, EventTypes.ORDER_PAID, event -> jdbcTemplate
                    .update("INSERT INTO message_side_effect (event_id) VALUES (?)", event.eventId())))
                    .isEqualTo(ConsumerExecutionResult.PROCESSED);
            resume.complete(null);
            assertThatThrownBy(() -> failure.get(30, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class).hasRootCauseMessage("injected business failure");
            receipts.markDead("winner", "late", "late failure");
            assertThat(status("winner")).isEqualTo("PROCESSED:0");
            assertThat(receipts.markProcessing("winner")).isFalse();
            assertThat(sideEffects("winner")).isOne();
        } finally {
            resume.complete(null);
            executor.shutdownNow();
        }
    }

    private void writeThenFail(OutboxEvent event) {
        jdbcTemplate.update("INSERT INTO message_side_effect(event_id) VALUES (?)", event.eventId());
        throw new IllegalStateException("injected business failure");
    }

    private int sideEffects(String id) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message_side_effect WHERE event_id = ?", Integer.class,
                id);
    }

    private String status() {
        return status("event-transaction-1");
    }

    private String status(String id) {
        return jdbcTemplate.queryForObject(
                "SELECT CONCAT(status, ':', retry_count) FROM processed_message WHERE message_id = ?", String.class,
                id);
    }

}
