package com.emall.payment.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.rpc.OrderPaymentSnapshot;
import com.emall.payment.channel.ChannelOperationStatus;
import com.emall.payment.channel.ChannelPaymentResult;
import com.emall.payment.channel.PaymentChannelClient;
import com.emall.payment.domain.PaymentStatus;
import com.emall.payment.domain.PaymentLedgerEntry;
import com.emall.payment.domain.LedgerDirection;
import com.emall.payment.domain.PaymentRefundOrder;
import com.emall.payment.domain.PaymentRefundStatus;
import com.emall.payment.repository.MybatisPlusPaymentSettlementRepository;
import com.emall.payment.repository.PaymentLedgerEntryMapper;
import com.emall.payment.repository.PaymentRefundOrderMapper;
import com.emall.payment.integration.OrderClient;
import com.emall.payment.repository.InMemoryOutboxRepository;
import com.emall.payment.repository.InMemoryPaymentSettlementRepository;
import com.emall.payment.repository.MybatisPlusPaymentRepository;
import com.emall.payment.repository.PaymentOrderMapper;
import com.emall.payment.repository.PaymentRouteMapper;
import com.emall.payment.security.PaymentCallbackReplayGuard;
import com.emall.payment.security.PaymentCallbackVerifier;
import java.math.BigDecimal;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;

abstract class PaymentIntentDatabaseContract {
    protected abstract DataSource database();

    @Test
    void ledgerReplayVerifiesThePostingAndConflictsRollBackTheOtherLeg() throws Exception {
        var db = database();
        var repo = settlement(db);
        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db));
        repo.saveLedgerIfAbsent(leg(71, "r1", "1.00"));
        assertThat(repo.saveLedgerIfAbsent(leg(72, "r1", "1.0")).ledgerId()).isEqualTo(71);
        assertThatThrownBy(() -> repo.saveLedgerIfAbsent(leg(71, "other", "1.00")))
                .isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThatThrownBy(() -> tx.executeWithoutResult(t -> {
            repo.saveLedgerIfAbsent(leg(73, "rolled-back", "1.00"));
            repo.saveLedgerIfAbsent(leg(74, "r1", "2.00"));
        })).isInstanceOf(org.springframework.dao.DataIntegrityViolationException.class);
        assertThat(new JdbcTemplate(db).queryForObject(
                "SELECT COUNT(*) FROM payment_ledger_entry WHERE reference_id = 'rolled-back'", Integer.class))
                .isZero();
    }

    @Test
    void refundClaimSurvivesRestartAndLeavesOtherDueWorkVisible() throws Exception {
        var db = database();
        var repo = settlement(db);
        var now = java.time.Instant.now();
        for (long id : new long[]{51, 52}) {
            repo.saveRefundIfAbsent(new PaymentRefundOrder(id, 17, "claim-" + id, "test", null, BigDecimal.ONE,
                    PaymentRefundStatus.CREATED, "test", now, now));
        }
        var cutoff = now.plusSeconds(2);
        var retry = cutoff.plusSeconds(60);
        assertThat(repo.deferDueRefund(51, PaymentRefundStatus.CREATED, cutoff, retry)).isTrue();
        var restarted = settlement(db);
        assertThat(restarted.deferDueRefund(51, PaymentRefundStatus.CREATED, cutoff, retry)).isFalse();
        assertThat(restarted.dueRefunds(PaymentRefundStatus.CREATED, cutoff, 1))
                .extracting(PaymentRefundOrder::refundId).containsExactly(52L);
        assertThat(restarted.dueRefunds(PaymentRefundStatus.CREATED, retry.plusSeconds(1), 2))
                .extracting(PaymentRefundOrder::refundId).containsExactly(52L, 51L);
    }

    private PaymentLedgerEntry leg(long id, String reference, String amount) {
        return new PaymentLedgerEntry(id, 17, 19, 21, LedgerDirection.CREDIT, "MERCHANT", new BigDecimal(amount), "CNY",
                "CAPTURE", reference, java.time.Instant.now());
    }

    private MybatisPlusPaymentSettlementRepository settlement(DataSource db) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(PaymentLedgerEntryMapper.class);
        config.addMapper(PaymentRefundOrderMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        var session = new SqlSessionTemplate(factory.getObject());
        return new MybatisPlusPaymentSettlementRepository(session.getMapper(PaymentRefundOrderMapper.class),
                session.getMapper(PaymentLedgerEntryMapper.class), null, null);
    }

    @Test
    void competingClientCannotOpenAnotherTradeAndRestartRecoversLostResponse() throws Exception {
        DataSource db = database();
        var channel = mock(PaymentChannelClient.class);
        var orders = mock(OrderClient.class);
        var amount = new BigDecimal("99.00");
        when(orders.paymentSnapshot(1001L)).thenReturn(new OrderPaymentSnapshot(1001, 2001, amount, "CNY", "CREATED"));
        var inChannel = new CountDownLatch(1);
        var dropReply = new CountDownLatch(1);
        var sql = new JdbcTemplate(db);
        when(channel.createPayment(anyString(), anyLong(), anyLong(), any(), anyString(), anyString()))
                .thenAnswer(call -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    assertThat(sql.queryForObject("SELECT status FROM payment_order WHERE payment_id = ?", String.class,
                            (long) call.getArgument(1))).isEqualTo("INITIATING");
                    inChannel.countDown();
                    assertThat(dropReply.await(10, TimeUnit.SECONDS)).isTrue();
                    throw new IllegalStateException("response lost after acceptance");
                });
        var first = service(db, channel, orders);
        var restarted = service(db, channel, orders);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var response = worker.submit(() -> first.create("web", 1001, 2001, amount, "alipay"));
            assertThat(inChannel.await(10, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> restarted.create("app", 1001, 2001, amount, "wechat"))
                    .hasMessageContaining("already has a payment intent");
            dropReply.countDown();
            assertThatThrownBy(() -> response.get(10, TimeUnit.SECONDS))
                    .hasRootCauseMessage("response lost after acceptance");
        } finally {
            dropReply.countDown();
            worker.shutdownNow();
        }
        var candidate = restarted.findInitiating(1).get(0);
        when(channel.findByMerchantPaymentId("alipay", candidate.paymentId())).thenReturn(Optional
                .of(new ChannelPaymentResult("trade-1", ChannelOperationStatus.PROCESSING, amount, "CNY", "accepted")));
        assertThat(restarted.recoverIntent(candidate).status()).isEqualTo(PaymentStatus.CREATED);
        var cutoff = java.time.Instant.now().plusSeconds(2);
        when(channel.queryPayment("alipay", "trade-1")).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new ChannelPaymentResult("trade-1", ChannelOperationStatus.SUCCEEDED, amount, "CNY", "settled");
        });
        var missingCallback = restarted.findAwaitingChannel(cutoff, 1).get(0);
        restarted.queryAwaitingChannel(missingCallback, cutoff);
        restarted.queryAwaitingChannel(missingCallback, cutoff);
        assertThat(sql.queryForObject("SELECT status FROM payment_order", String.class)).isEqualTo("SUCCEEDED");
        verify(channel).queryPayment("alipay", "trade-1");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM payment_order", Long.class)).isOne();
        verify(channel, times(1)).createPayment(anyString(), anyLong(), anyLong(), any(), anyString(), anyString());
    }

    private PaymentService service(DataSource db, PaymentChannelClient channel, OrderClient orders) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.addMapper(PaymentOrderMapper.class);
        configuration.addMapper(PaymentRouteMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        var repository = new MybatisPlusPaymentRepository(session.getMapper(PaymentOrderMapper.class),
                session.getMapper(PaymentRouteMapper.class));
        var service = new PaymentService(repository, new InMemoryPaymentSettlementRepository(),
                new InMemoryOutboxRepository(), new SnowflakeIdGenerator(1), orders,
                mock(PaymentCallbackVerifier.class), mock(PaymentCallbackReplayGuard.class), channel);
        service.configureLocalTransaction(new DataSourceTransactionManager(db));
        return service;
    }
}
