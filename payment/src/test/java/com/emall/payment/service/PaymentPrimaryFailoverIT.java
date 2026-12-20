package com.emall.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.EventTypes;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyRecordMapper;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.MybatisPlusIdempotencyRepositorySupport;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskGuard;
import com.emall.payment.channel.ChannelOperationStatus;
import com.emall.payment.channel.ChannelRefundResult;
import com.emall.payment.channel.PaymentChannelClient;
import com.emall.payment.domain.PaymentStatus;
import com.emall.payment.integration.OrderClient;
import com.emall.payment.repository.MybatisPlusOutboxRepository;
import com.emall.payment.repository.MybatisPlusPaymentRepository;
import com.emall.payment.repository.PaymentOrderMapper;
import com.emall.payment.repository.PaymentOutboxEventMapper;
import com.emall.payment.repository.PaymentRouteMapper;
import com.emall.payment.security.PaymentCallbackReplayGuard;
import com.emall.payment.security.PaymentCallbackVerifier;
import com.emall.testsupport.LocalMySql;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.client.ResourceAccessException;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
@DisabledIfSystemProperty(named = "emall.integration.require-docker", matches = "true")
class PaymentPrimaryFailoverIT {
    private static final BigDecimal AMOUNT = new BigDecimal("21.00");

    @Test
    void committedCaptureSurvivesPromotionAndCompetingConfirmationRetries(@TempDir Path work) throws Exception {
        Path home = Path.of(System.getProperty("emall.mysql.home"));
        try (var source = new LocalMySql(home, Files.createDirectory(work.resolve("source")), "emall_pay", "app");
                var replica = new LocalMySql(home, Files.createDirectory(work.resolve("copy")), "emall_pay", "app")) {
            source.start(61);
            replica.start(62);
            replica.follow(source);
            var primary = new DriverManagerDataSource(source.url(), "app", source.password());
            var standby = new DriverManagerDataSource(replica.url(), "app", replica.password());
            var live = new JdbcTemplate(primary);
            var promoted = new JdbcTemplate(standby);
            Flyway.configure().dataSource(primary).load().migrate();
            live.update("""
                    INSERT INTO payment_order (payment_id, request_id, order_id, user_id, amount, channel,
                        channel_trade_no, status, order_confirmed, created_at, updated_at)
                    VALUES (831, 'takeover', 832, 833, 21.00, 'test', 'trade-831', 'CREATED', false, NOW(), NOW())
                    """);
            var unavailable = mock(OrderClient.class);
            when(unavailable.confirmPayment(832, 831, AMOUNT, "CNY", "trade-831"))
                    .thenThrow(new ResourceAccessException("confirmation response lost"));
            var channel = mock(PaymentChannelClient.class);
            var original = service(primary, channel, unavailable, 1);
            var captured = original.callback("trade-831", 831, AMOUNT);
            assertThat(captured.status()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(captured.orderConfirmed()).isFalse();
            assertCapture(live);

            // Promote only a caught-up replica after fencing the old primary.
            var checkpoint = live.queryForObject("SELECT @@GLOBAL.gtid_executed", String.class);
            assertThat(checkpoint).isNotBlank();
            assertThat(promoted.queryForObject("SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 15)", Integer.class, checkpoint))
                    .isZero();
            assertCapture(promoted);
            var admin = new JdbcTemplate(new DriverManagerDataSource(replica.url(), "root", replica.password()));
            assertThat(admin.queryForObject("SELECT @@GLOBAL.super_read_only", Integer.class)).isOne();
            source.crash();
            admin.execute("STOP REPLICA");
            admin.execute("SET GLOBAL super_read_only=OFF");
            admin.execute("SET GLOBAL read_only=OFF");

            var orders = mock(OrderClient.class);
            var first = service(standby, channel, orders, 2);
            var second = service(standby, channel, orders, 3);
            replayTogether(first, second, orders);
            assertThat(second.get(831).orderConfirmed()).isTrue();
            assertCapture(promoted);
            assertThat(promoted.queryForObject("SELECT COUNT(*) FROM payment_refund_order", Integer.class)).isZero();

            assertThat(first.refund(831).status()).isEqualTo(PaymentStatus.REFUNDING);
            var intent = first.findCreatedRefunds(1).get(0);
            when(channel.requestRefund(anyString(), anyLong(), anyString(), anyString(), any(), anyString()))
                    .thenAnswer(call -> {
                        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                        return new ChannelRefundResult("refund-831", ChannelOperationStatus.SUCCEEDED, "accepted");
                    });
            assertThat(second.resumeRefund(intent).status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(first.resumeRefund(intent).status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(second.callback("trade-831", 831, AMOUNT).status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(promoted.queryForList("SELECT event_type FROM outbox_event ORDER BY aggregate_version",
                    String.class)).containsExactly(EventTypes.PAYMENT_SUCCEEDED, EventTypes.PAYMENT_REFUNDED);
            assertThat(promoted.queryForList("SELECT CONCAT(business_type, ':', direction) FROM payment_ledger_entry",
                    String.class))
                    .containsExactlyInAnyOrder("PAYMENT:DEBIT", "PAYMENT:CREDIT", "REFUND:DEBIT", "REFUND:CREDIT");
            assertThat(promoted.queryForObject("""
                    SELECT SUM(IF(direction = 'DEBIT', amount, -amount)) FROM payment_ledger_entry
                    """, BigDecimal.class)).isZero();
        }
    }

    private void replayTogether(PaymentService first, PaymentService second, OrderClient orders) throws Exception {
        int requests = 8;
        var entered = new CountDownLatch(requests);
        when(orders.confirmPayment(832, 831, AMOUNT, "CNY", "trade-831")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            entered.countDown();
            assertThat(entered.await(20, TimeUnit.SECONDS)).isTrue();
            return true;
        });
        var executor = Executors.newFixedThreadPool(requests);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int i = 0; i < requests; i++) {
                boolean callback = i % 2 == 0;
                results.add(executor.submit(
                        () -> (callback ? first.callback("trade-831", 831, AMOUNT) : second.retryOrderConfirmation(831))
                                .orderConfirmed()));
            }
            for (var result : results) {
                assertThat(result.get(30, TimeUnit.SECONDS)).isTrue();
            }
        } finally {
            executor.shutdownNow();
            assertThat(executor.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    private void assertCapture(JdbcTemplate sql) {
        assertThat(sql.queryForList("SELECT direction FROM payment_ledger_entry WHERE payment_id=831 AND amount=21.00",
                String.class)).containsExactlyInAnyOrder("DEBIT", "CREDIT");
        assertThat(sql.queryForList("SELECT event_type FROM outbox_event", String.class))
                .containsExactly(EventTypes.PAYMENT_SUCCEEDED);
        assertThat(sql.queryForList("SELECT status FROM idempotency_record", String.class))
                .containsExactly("SUCCEEDED");
    }

    private PaymentService service(DataSource db, PaymentChannelClient channel, OrderClient orders, int worker)
            throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(PaymentOrderMapper.class);
        config.addMapper(PaymentRouteMapper.class);
        config.addMapper(PaymentOutboxEventMapper.class);
        config.addMapper(IdempotencyRecordMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        var session = new SqlSessionTemplate(factory.getObject());
        var repository = new MybatisPlusPaymentRepository(session.getMapper(PaymentOrderMapper.class),
                session.getMapper(PaymentRouteMapper.class));
        var journal = new MybatisPlusIdempotencyRepositorySupport(session.getMapper(IdempotencyRecordMapper.class)) {
        };
        var outbox = new MybatisPlusOutboxRepository(session.getMapper(PaymentOutboxEventMapper.class),
                new ObjectMapper().findAndRegisterModules());
        return new PaymentService(repository, PaymentIntentDatabaseContract.settlement(db), outbox,
                new SnowflakeIdGenerator(worker), orders, mock(PaymentCallbackVerifier.class),
                mock(PaymentCallbackReplayGuard.class), channel, ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                BusinessMetrics.noop(), IdentityAccessGuard.noop(), RiskGuard.noop(),
                new IdempotencyService(journal, Clock.systemUTC(), Duration.ofSeconds(30), Duration.ofDays(1)),
                ShardRouteIndex.local(),
                new PaymentTransactions(new DataSourceTransactionManager(db), null, 5, "jdbc"));
    }
}
