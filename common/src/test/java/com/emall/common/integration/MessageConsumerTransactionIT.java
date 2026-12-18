package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.messaging.DeadMessageException;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.Map;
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
    private static MybatisPlusProcessedMessageRepositorySupport receipts;

    @BeforeAll
    static void startDatabase() throws Exception {
        jdbcTemplate = new JdbcTemplate(MYSQL.dataSource());
        jdbcTemplate.execute("""
                CREATE TABLE processed_message (
                    message_id VARCHAR(128) PRIMARY KEY,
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
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(ProcessedMessageRecordMapper.class);
        receipts = new MybatisPlusProcessedMessageRepositorySupport(mapper) {
        };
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
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message_side_effect", Integer.class)).isZero();
        assertThat(status()).isEqualTo("FAILED:1");

        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, this::writeThenFail))
                .isInstanceOf(DeadMessageException.class);
        assertThat(jdbcTemplate.queryForObject("SELECT COUNT(*) FROM message_side_effect", Integer.class)).isZero();
        assertThat(status()).isEqualTo("DEAD:2");
        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, ignored -> {
            throw new AssertionError("must not repeat side effects");
        })).isInstanceOf(DeadMessageException.class);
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

    private void writeThenFail(OutboxEvent event) {
        jdbcTemplate.update("INSERT INTO message_side_effect(event_id) VALUES (?)", event.eventId());
        throw new IllegalStateException("injected business failure");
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
