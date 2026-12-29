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
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskGuard;
import com.emall.common.web.OutboundHttpClientFactory;
import com.emall.common.web.OutboundHttpClientProperties;
import com.emall.common.rpc.OrderPaymentSnapshot;
import com.emall.payment.channel.ChannelOperationStatus;
import com.emall.payment.channel.ChannelPaymentResult;
import com.emall.payment.channel.HttpPaymentChannelClient;
import com.emall.payment.channel.PaymentChannelClient;
import com.emall.payment.channel.PaymentChannelProperties;
import com.emall.payment.domain.PaymentStatus;
import com.emall.payment.domain.PaymentChannelStatement;
import com.emall.payment.domain.ReconciliationStatus;
import com.emall.payment.domain.StatementType;
import com.emall.payment.domain.PaymentLedgerEntry;
import com.emall.payment.domain.LedgerDirection;
import com.emall.payment.domain.PaymentRefundOrder;
import com.emall.payment.domain.PaymentRefundStatus;
import com.emall.payment.repository.MybatisPlusPaymentSettlementRepository;
import com.emall.payment.repository.PaymentLedgerEntryMapper;
import com.emall.payment.repository.PaymentRefundOrderMapper;
import com.emall.payment.integration.OrderClient;
import com.emall.payment.repository.InMemoryOutboxRepository;
import com.emall.payment.repository.InMemoryPaymentRepository;
import com.emall.payment.repository.MybatisPlusPaymentRepository;
import com.emall.payment.repository.PaymentOrderMapper;
import com.emall.payment.repository.PaymentRouteMapper;
import com.emall.payment.repository.PaymentChannelStatementMapper;
import com.emall.payment.repository.PaymentReconciliationRecordMapper;
import com.emall.payment.security.PaymentCallbackReplayGuard;
import com.emall.payment.security.PaymentCallbackVerifier;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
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
    void acceptedHttpChargesTimeOutWithoutHoldingTheOnlyConnectionAndRecoverByLookup() throws Exception {
        long firstOrder = 9511;
        long secondOrder = 9512;
        var orderIds = List.of(firstOrder, secondOrder);
        var amount = new BigDecimal("12.34");
        var orders = mock(OrderClient.class);
        for (long orderId : orderIds) {
            when(orders.paymentSnapshot(orderId))
                    .thenReturn(new OrderPaymentSnapshot(orderId, 711, amount, "CNY", "CREATED"));
        }
        var poolConfig = new HikariConfig();
        poolConfig.setDataSource(database());
        poolConfig.setMaximumPoolSize(1);
        poolConfig.setConnectionTimeout(1500);
        var http = new OutboundHttpClientProperties();
        http.setReadTimeout(Duration.ofSeconds(25));
        http.setTotalTimeout(Duration.ofSeconds(25));
        http.setBulkheadMaxConcurrent(2);
        try (var db = new HikariDataSource(poolConfig);
                var downstream = new StalledPaymentChannel(firstOrder);
                var clients = new OutboundHttpClientFactory(http)) {
            var channelConfig = new PaymentChannelProperties();
            channelConfig.setBaseUrl(downstream.url());
            channelConfig.setTimeout(Duration.ofSeconds(5));
            var channel = new HttpPaymentChannelClient(clients, channelConfig);
            var original = service(db, channel, orders);
            var sql = new JdbcTemplate(db);
            var callers = Executors.newFixedThreadPool(2);
            try {
                var pending = new ArrayList<Future<?>>();
                for (long orderId : orderIds) {
                    pending.add(callers.submit(() -> original.create("slow-" + orderId, orderId, 711, amount, "test")));
                }
                assertThat(downstream.awaitBoth(Duration.ofSeconds(10))).as("Both POST requests accepted").isTrue();
                assertThat(db.getHikariPoolMXBean().getActiveConnections()).isZero();
                assertThat(sql.queryForList("SELECT status FROM payment_order WHERE order_id IN (?,?)", String.class,
                        firstOrder, secondOrder)).containsExactly("INITIATING", "INITIATING");
                assertThat(pending).noneMatch(Future::isDone);
                for (var call : pending) {
                    assertThatThrownBy(() -> call.get(10, TimeUnit.SECONDS)).isInstanceOf(ExecutionException.class)
                            .cause().isInstanceOfSatisfying(BusinessException.class,
                                    error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
                }
                assertThat(sql.queryForObject("SELECT COUNT(*) FROM payment_ledger_entry WHERE order_id IN (?,?)",
                        Integer.class, firstOrder, secondOrder)).isZero();
                var restarted = service(db, channel, orders);
                var backlog =
                        restarted.findInitiating(100).stream().filter(p -> orderIds.contains(p.orderId())).toList();
                assertThat(backlog).hasSize(2);
                for (var intent : backlog) {
                    assertThat(restarted.recoverIntent(intent).status()).isEqualTo(PaymentStatus.SUCCEEDED);
                    assertThat(restarted.recoverIntent(intent).status()).isEqualTo(PaymentStatus.SUCCEEDED);
                    assertThat(sql.queryForList("SELECT direction FROM payment_ledger_entry WHERE payment_id=?",
                            String.class, intent.paymentId())).containsExactlyInAnyOrder("DEBIT", "CREDIT");
                    assertThat(sql.queryForList("SELECT amount FROM payment_ledger_entry WHERE payment_id=?",
                            BigDecimal.class, intent.paymentId()))
                            .allSatisfy(value -> assertThat(value).isEqualByComparingTo(amount));
                }
                assertThat(downstream.postCount()).isEqualTo(2);
                assertThat(downstream.lookupCount()).isEqualTo(2);
                assertThat(restarted.findInitiating(100)).noneMatch(p -> orderIds.contains(p.orderId()));
            } finally {
                callers.shutdownNow();
                sql.update("DELETE FROM payment_ledger_entry WHERE order_id IN (?,?)", firstOrder, secondOrder);
                sql.update("DELETE FROM payment_route_index WHERE order_id IN (?,?)", firstOrder, secondOrder);
                sql.update("DELETE FROM payment_order WHERE order_id IN (?,?)", firstOrder, secondOrder);
            }
        }
    }

    @Test
    void rollsBackTheReconciliationRecordAndStatementFlagTogether() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var settlements = org.mockito.Mockito.spy(settlement(db));
        var reconciliation = new PaymentStatementReconciler(new InMemoryPaymentRepository(), settlements,
                new SnowflakeIdGenerator(1), ShardRoutingOperations.noop(), ShardRouteIndex.local(),
                OwnershipGuard.noop(), BusinessMetrics.noop(),
                new PaymentTransactions(new DataSourceTransactionManager(db), null, 5, "jdbc"));
        var statement = reconciliation.ingestChannelStatement("test", "rollback-trade", 9611, BigDecimal.ONE,
                StatementType.PAYMENT, java.time.Instant.now());
        long id = statement.statementId();
        try {
            org.mockito.Mockito.doAnswer(call -> {
                call.callRealMethod();
                throw new IllegalStateException("failure after statement update");
            }).doCallRealMethod().when(settlements).markStatementReconciled(id);
            String count = "SELECT COUNT(*) FROM payment_reconciliation_record WHERE statement_id=?";

            assertThatThrownBy(() -> reconciliation.reconcileStatement(id)).isInstanceOf(IllegalStateException.class)
                    .hasMessage("failure after statement update");
            assertThat(sql.queryForObject(count, Integer.class, id)).isZero();
            assertThat(settlements.findUnreconciledStatementById(id)).isPresent();

            assertThat(reconciliation.reconcileStatement(id).status())
                    .isEqualTo(ReconciliationStatus.PAYMENT_NOT_FOUND);
            assertThat(sql.queryForObject(count, Integer.class, id)).isOne();
            assertThat(settlements.findUnreconciledStatementById(id)).isEmpty();
        } finally {
            sql.update("DELETE FROM payment_reconciliation_record WHERE statement_id=?", id);
            sql.update("DELETE FROM payment_channel_statement WHERE statement_id=?", id);
        }
    }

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

    @Test
    void poisonedPagesCannotStarveLaterStatementsAndStaleClaimCannotQuarantineAnotherAttempt() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var first = settlement(db);
        var restarted = settlement(db);
        var now = java.time.Instant.now();
        var executor = Executors.newFixedThreadPool(2);
        try {
            for (long id = 901; id <= 905; id++) {
                first.saveStatementIfAbsent(new PaymentChannelStatement(id, "test", "queue-" + id, 617, BigDecimal.ONE,
                        StatementType.PAYMENT, now, false, now));
            }
            sql.update("UPDATE payment_channel_statement SET next_attempt_at='2020-01-01' WHERE payment_id=617");
            var candidates = first.dueStatements(2);
            assertThat(candidates).extracting(w -> w.statement().statementId()).containsExactly(901L, 902L);
            var gate = new CountDownLatch(1);
            var a = executor.submit(() -> {
                gate.await();
                return first.claimStatement(candidates.get(0));
            });
            var b = executor.submit(() -> {
                gate.await();
                return restarted.claimStatement(candidates.get(0));
            });
            gate.countDown();
            assertThat(a.get(5, TimeUnit.SECONDS) ^ b.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(restarted.claimStatement(candidates.get(1))).isTrue();
            for (var work : restarted.dueStatements(2)) {
                assertThat(restarted.claimStatement(work)).isTrue();
            }
            assertThat(restarted.dueStatements(1)).extracting(w -> w.statement().statementId()).containsExactly(905L);
            sql.update("UPDATE payment_channel_statement SET next_attempt_at='2020-01-01' WHERE payment_id=617");
            var routes = org.mockito.Mockito.spy(ShardRouteIndex.local());
            org.mockito.Mockito.doAnswer(call -> {
                if (!"905".equals(call.getArgument(1))) {
                    throw new IllegalStateException("directory unavailable for an older statement");
                }
                return call.callRealMethod();
            }).when(routes).publishActiveCommittedUnique(anyString(), anyString(), anyLong(), any());
            var channel = mock(PaymentChannelClient.class);
            var payments =
                    service(db, channel, mock(OrderClient.class), IdentityAccessGuard.noop(), RiskGuard.noop(), routes);
            var workers = mock(com.emall.common.task.PartitionedShardWorkCoordinator.class);
            when(workers.execute(anyString(), anyString(), org.mockito.ArgumentMatchers.anyInt(), any(), any()))
                    .thenAnswer(call -> call
                            .getArgument(4,
                                    com.emall.common.task.PartitionedShardWorkCoordinator.ShardPartitionTask.class)
                            .run(mock(com.emall.common.task.PartitionedShardWorkCoordinator.PartitionLease.class)));
            var job = new com.emall.payment.job.PaymentCompensationJob(payments, workers, 1,
                    java.time.Duration.ofSeconds(30));
            assertThat(job.reconcileChannelStatements(2)).isEqualTo(2);
            assertThat(job.reconcileChannelStatements(2)).isEqualTo(2);
            assertThat(job.reconcileChannelStatements(2)).isEqualTo(1);
            assertThat(sql.queryForObject("SELECT status FROM payment_reconciliation_record WHERE statement_id=905",
                    String.class)).isEqualTo("PAYMENT_NOT_FOUND");
            org.mockito.Mockito.verifyNoInteractions(channel);
            assertThat(restarted.dueStatements(2)).isEmpty();

            sql.update("UPDATE payment_channel_statement SET reconcile_attempt=11, next_attempt_at='2020-01-01'"
                    + " WHERE statement_id=901");
            var twelfth = restarted.dueStatements(1).get(0);
            assertThat(restarted.claimStatement(twelfth)).isTrue();
            sql.update("UPDATE payment_channel_statement SET next_attempt_at='2020-01-01' WHERE statement_id=901");
            var thirteenth = first.dueStatements(1).get(0);
            assertThat(first.claimStatement(thirteenth)).isTrue();
            assertThat(restarted.flagFailedStatementForReview(twelfth)).isFalse();
            assertThat(first.flagFailedStatementForReview(thirteenth)).isTrue();
            assertThat(first.flagFailedStatementForReview(thirteenth)).isFalse();
            sql.update("UPDATE payment_channel_statement SET next_attempt_at='2020-01-01' WHERE statement_id=901");
            assertThat(restarted.dueStatements(1)).isEmpty();
            assertThat(restarted.findStatementForReview(901, 888)).isEmpty();
            assertThat(restarted.findStatementForReview(901, 617)).isPresent();
            assertThat(restarted.findUnreconciledStatementById(901)).isPresent();
        } finally {
            executor.shutdownNow();
            sql.update("DELETE FROM payment_reconciliation_record WHERE payment_id=617");
            sql.update("DELETE FROM payment_channel_statement WHERE payment_id=617");
        }
    }

    private PaymentLedgerEntry leg(long id, String reference, String amount) {
        return new PaymentLedgerEntry(id, 17, 19, 21, LedgerDirection.CREDIT, "MERCHANT", new BigDecimal(amount), "CNY",
                "CAPTURE", reference, java.time.Instant.now());
    }

    static MybatisPlusPaymentSettlementRepository settlement(DataSource db) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(PaymentLedgerEntryMapper.class);
        config.addMapper(PaymentRefundOrderMapper.class);
        config.addMapper(PaymentChannelStatementMapper.class);
        config.addMapper(PaymentReconciliationRecordMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        var session = new SqlSessionTemplate(factory.getObject());
        return new MybatisPlusPaymentSettlementRepository(session.getMapper(PaymentRefundOrderMapper.class),
                session.getMapper(PaymentLedgerEntryMapper.class),
                session.getMapper(PaymentChannelStatementMapper.class),
                session.getMapper(PaymentReconciliationRecordMapper.class));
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
        return service(db, channel, orders, IdentityAccessGuard.noop(), RiskGuard.noop());
    }

    @Test
    void cachedPaymentHintCannotCreateOrReconcileAStatement() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        long id = 871;
        long owner = 872;
        var index = com.emall.testsupport.StaleRouteHint.withCachedOwner(owner + 1);
        var channel = mock(PaymentChannelClient.class);
        var payments =
                service(db, channel, mock(OrderClient.class), IdentityAccessGuard.noop(), RiskGuard.noop(), index);
        var kind = com.emall.payment.domain.StatementType.PAYMENT;
        var at = java.time.Instant.now();
        sql.update("""
                INSERT INTO payment_order (payment_id, request_id, order_id, user_id, amount, channel, channel_trade_no,
                    status, order_confirmed, created_at, updated_at)
                VALUES (871, 'route-audit', 872, 873, 2.00, 'test', 'route-proof', 'SUCCEEDED', true, NOW(), NOW())
                """);
        try {
            assertThat(index.resolveRequired("payment-id", "871", id)).isEqualTo(owner + 1);
            assertThatThrownBy(() -> payments.get(id)).hasMessageContaining("global shard route");
            assertThatThrownBy(
                    () -> payments.ingestChannelStatement("test", "route-proof", id, new BigDecimal("2"), kind, at))
                    .hasMessageContaining("global shard route");
            assertThatThrownBy(() -> payments.refund(id)).hasMessageContaining("global shard route");
            assertThatThrownBy(() -> payments.callback("route-proof", id, new BigDecimal("2")))
                    .hasMessageContaining("global shard route");
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM payment_channel_statement WHERE payment_id=871",
                    Integer.class)).isZero();
            index.bindUnique("payment-id", "871", owner);
            assertThat(payments.get(id).orderId()).isEqualTo(owner);
            var statement = payments.ingestChannelStatement("test", "route-proof", id, new BigDecimal("2"), kind, at);
            String statementKey = Long.toString(statement.statementId());
            assertThat(index.authoritativeOwner("payment-statement-id", statementKey)).hasValue(owner);
            index.removeIfOwned("payment-statement-id", statementKey, owner);
            assertThatThrownBy(() -> payments.reconcileStatement(statement.statementId()))
                    .hasMessageContaining("global shard route");
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_record WHERE payment_id=871",
                    Integer.class)).isZero();
            index.bindUnique("payment-statement-id", statementKey, owner);
            payments.reconcileStatement(statement.statementId());
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM payment_reconciliation_record WHERE payment_id=871",
                    Integer.class)).isOne();
            payments.refund(id);
            var refunds = settlement(db);
            var refund = refunds.findRefundByRequestId("refund-871").orElseThrow();
            String refundKey = Long.toString(refund.refundId());
            assertThat(index.authoritativeOwner("payment-refund-id", refundKey)).hasValue(owner);
            index.removeIfOwned("payment-refund-id", refundKey, owner);
            assertThatThrownBy(() -> payments.submitRefund(refund.refundId()))
                    .hasMessageContaining("global shard route");
            assertThatThrownBy(() -> payments.refreshRefund(refund.refundId()))
                    .hasMessageContaining("global shard route");
            index.removeIfOwned("payment-id", Long.toString(id), owner);
            assertThatThrownBy(() -> payments.resumeRefund(refund)).hasMessageContaining("global shard route");
            assertThat(index.authoritativeOwner("payment-refund-id", refundKey)).isEmpty();
            assertThat(refunds.findRefundById(refund.refundId())).contains(refund);
            org.mockito.Mockito.verifyNoInteractions(channel);
        } finally {
            sql.update("DELETE FROM payment_reconciliation_record WHERE payment_id=871");
            sql.update("DELETE FROM payment_channel_statement WHERE payment_id=871");
            sql.update("DELETE FROM payment_refund_order WHERE payment_id=871");
            sql.update("DELETE FROM payment_order WHERE payment_id=871");
        }
    }

    @Test
    void committedWorkRepublishesMissingRoutesBeforeAnyChannelEffectOrReconciliation() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var orders = mock(OrderClient.class);
        var channel = mock(PaymentChannelClient.class);
        var routes = org.mockito.Mockito.spy(ShardRouteIndex.local());
        var unavailable = new java.util.concurrent.atomic.AtomicReference<>("payment-id");
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.callRealMethod();
        }).when(routes).claimRetainedOwner(anyString(), anyString(), anyLong());
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            if (call.getArgument(0).equals(unavailable.get())) {
                throw new IllegalStateException("directory unavailable");
            }
            return call.callRealMethod();
        }).when(routes).publishActiveCommittedUnique(anyString(), anyString(), anyLong(), any());
        org.mockito.Mockito.doAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return call.callRealMethod();
        }).when(routes).ownerBeforeMutation(anyString(), anyLong());
        var amount = new BigDecimal("17.00");
        when(orders.paymentSnapshot(9401L)).thenReturn(new OrderPaymentSnapshot(9401, 9402, amount, "CNY", "CREATED"));
        var original = service(db, channel, orders, IdentityAccessGuard.noop(), RiskGuard.noop(), routes);
        assertThatThrownBy(() -> original.create("witness-payment", 9401, 9402, amount, "test"))
                .hasMessageContaining("directory unavailable");
        long id = sql.queryForObject("SELECT payment_id FROM payment_order WHERE order_id=9401", Long.class);
        try {
            org.mockito.Mockito.verifyNoInteractions(channel);
            var restarted = service(db, channel, orders, IdentityAccessGuard.noop(), RiskGuard.noop(), routes);
            var pending =
                    restarted.findInitiating(100).stream().filter(p -> p.paymentId() == id).findFirst().orElseThrow();
            unavailable.set("");
            when(channel.createPayment("witness-payment", id, 9401, amount, "CNY", "test")).thenAnswer(call -> {
                assertThat(routes.authoritativeOwner("payment-id", Long.toString(id))).hasValue(9401);
                return new ChannelPaymentResult("trade-9401", ChannelOperationStatus.PROCESSING, amount, "CNY",
                        "accepted");
            });
            restarted.recoverIntent(pending);
            when(orders.confirmPayment(9401, id, amount, "CNY", "trade-9401")).thenReturn(true);
            assertThat(restarted.callback("trade-9401", id, amount).status()).isEqualTo(PaymentStatus.SUCCEEDED);
            unavailable.set("payment-refund-id");
            assertThatThrownBy(() -> restarted.refund(id)).hasMessageContaining("directory unavailable");
            var refund = settlement(db).findRefundByRequestId("refund-" + id).orElseThrow();
            assertThat(refund.status()).isEqualTo(PaymentRefundStatus.CREATED);
            unavailable.set("");
            when(channel.requestRefund(refund.requestId(), refund.refundId(), "test", "trade-9401", amount, "CNY"))
                    .thenAnswer(call -> {
                        assertThat(routes.authoritativeOwner("payment-refund-id", Long.toString(refund.refundId())))
                                .hasValue(9401);
                        return new com.emall.payment.channel.ChannelRefundResult("refund-trade",
                                ChannelOperationStatus.SUCCEEDED, "settled");
                    });
            assertThat(restarted.resumeRefund(refund).status()).isEqualTo(PaymentStatus.REFUNDED);
            assertThat(restarted.resumeRefund(refund).status()).isEqualTo(PaymentStatus.REFUNDED);
            verify(channel).requestRefund(refund.requestId(), refund.refundId(), "test", "trade-9401", amount, "CNY");
            var at = java.time.Instant.now();
            var kind = com.emall.payment.domain.StatementType.REFUND;
            unavailable.set("payment-statement-id");
            assertThatThrownBy(() -> restarted.ingestChannelStatement("test", "trade-9401", id, amount, kind, at))
                    .hasMessageContaining("directory unavailable");
            var statement = settlement(db).findUnreconciledStatements(100).stream().filter(s -> s.paymentId() == id)
                    .findFirst().orElseThrow();
            unavailable.set("");
            assertThatThrownBy(() -> restarted.reviewStatement(statement.statementId(), id))
                    .hasMessageContaining("awaiting review");
            sql.update("UPDATE payment_channel_statement SET review_required=TRUE WHERE statement_id=?",
                    statement.statementId());
            var first = restarted.reviewStatement(statement.statementId(), id);
            assertThat(settlement(db).findStatementForReview(statement.statementId(), id)).isEmpty();
            assertThat(first.status()).isEqualTo(com.emall.payment.domain.ReconciliationStatus.MATCHED);
            var settlements = settlement(db);
            var duplicate = new com.emall.payment.domain.PaymentReconciliationRecord(-77, first.statementId(), id,
                    first.channelTradeNo(), first.statementType(), first.status(), "retry", first.createdAt());
            var stored = settlements.saveReconciliationIfAbsent(duplicate);
            assertThat(stored.recordId()).isEqualTo(first.recordId());
            assertThat(stored.message()).isEqualTo(first.message());
            var unrelated = new com.emall.payment.domain.PaymentReconciliationRecord(first.recordId(), -77, id,
                    first.channelTradeNo(), first.statementType(), first.status(), "collision", first.createdAt());
            assertThatThrownBy(() -> settlements.saveReconciliationIfAbsent(unrelated))
                    .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
            assertThat(restarted.ingestChannelStatement("test", "trade-9401", id, amount, kind, at).statementId())
                    .isEqualTo(statement.statementId());
            assertThat(
                    sql.queryForObject("SELECT COUNT(*) FROM payment_ledger_entry WHERE payment_id=?", Long.class, id))
                    .isEqualTo(4L);
        } finally {
            sql.update("DELETE FROM payment_reconciliation_record WHERE payment_id=?", id);
            sql.update("DELETE FROM payment_channel_statement WHERE payment_id=?", id);
            sql.update("DELETE FROM payment_ledger_entry WHERE payment_id=?", id);
            sql.update("DELETE FROM payment_refund_order WHERE payment_id=?", id);
            sql.update("DELETE FROM payment_route_index WHERE payment_id=?", id);
            sql.update("DELETE FROM payment_order WHERE payment_id=?", id);
        }
    }

    @Test
    void aDelayedCancellationCannotUndoAnotherWorkersConfirmation() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var delayed = mock(OrderClient.class);
        var live = mock(OrderClient.class);
        var channel = mock(PaymentChannelClient.class);
        var first = service(db, channel, delayed);
        var second = service(db, channel, live);
        var reading = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var amount = new BigDecimal("2.00");
        when(delayed.paymentSnapshot(832)).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            reading.countDown();
            assertThat(resume.await(10, TimeUnit.SECONDS)).isTrue();
            return new OrderPaymentSnapshot(832, 833, amount, "CNY", "CANCELLED");
        });
        when(live.confirmPayment(832, 831, amount, "CNY", "trade-831")).thenReturn(true);
        sql.update("""
                INSERT INTO payment_order (payment_id, request_id, order_id, user_id, amount, channel,
                    channel_trade_no, status, order_confirmed, created_at, updated_at)
                VALUES (831, 'confirmation-race', 832, 833, 2.00, 'test', 'trade-831', 'SUCCEEDED', false, NOW(), NOW())
                """);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var response = worker.submit(() -> first.retryOrderConfirmation(831));
            assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(second.retryOrderConfirmation(831).orderConfirmed()).isTrue();
            resume.countDown();
            var result = response.get(10, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(PaymentStatus.SUCCEEDED);
            assertThat(result.orderConfirmed()).isTrue();
            assertThat(second.get(831)).isEqualTo(result);
            assertThat(
                    sql.queryForObject("SELECT COUNT(*) FROM payment_refund_order WHERE payment_id=831", Integer.class))
                    .isZero();
            assertThat(second.refund(831).status()).isEqualTo(PaymentStatus.REFUNDING);
            assertThat(first.get(831).orderConfirmed()).isTrue();
        } finally {
            resume.countDown();
            worker.shutdownNow();
            sql.update("DELETE FROM payment_refund_order WHERE payment_id=831");
            sql.update("DELETE FROM payment_order WHERE payment_id=831");
        }
    }

    @Test
    void refundAuthorizesOutsideTheTransactionEvenOnReplay() throws Exception {
        var db = database();
        var sql = new JdbcTemplate(db);
        var identity = mock(IdentityAccessGuard.class);
        var risk = mock(RiskGuard.class);
        var service = service(db, mock(PaymentChannelClient.class), mock(OrderClient.class), identity, risk);
        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db));
        tx.executeWithoutResult(status -> assertThatThrownBy(() -> service.refund(721))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("outside a database transaction"));
        when(identity.requireAccess(any(), anyLong(), anyString(), anyString())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return null;
        }).thenThrow(new IllegalStateException("access revoked"));
        when(risk.check(any())).thenAnswer(call -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return null;
        });
        sql.update("""
                INSERT INTO payment_order (payment_id, request_id, order_id, user_id, amount, channel,
                    status, order_confirmed, created_at, updated_at)
                VALUES (721, 'refund-boundary', 722, 723, 2.00, 'test', 'SUCCEEDED', true, NOW(), NOW())
                """);
        try {
            assertThat(service.refund(721).status()).isEqualTo(PaymentStatus.REFUNDING);
            assertThatThrownBy(() -> service.refund(721)).hasMessageContaining("access revoked");
            assertThat(
                    sql.queryForObject("SELECT COUNT(*) FROM payment_refund_order WHERE payment_id=721", Integer.class))
                    .isOne();
            verify(risk).check(any());
        } finally {
            sql.update("DELETE FROM payment_refund_order WHERE payment_id=721");
            sql.update("DELETE FROM payment_order WHERE payment_id=721");
        }
    }

    private PaymentService service(DataSource db, PaymentChannelClient channel, OrderClient orders,
            IdentityAccessGuard identity, RiskGuard risk) throws Exception {
        return service(db, channel, orders, identity, risk, ShardRouteIndex.local());
    }

    private PaymentService service(DataSource db, PaymentChannelClient channel, OrderClient orders,
            IdentityAccessGuard identity, RiskGuard risk, ShardRouteIndex routes) throws Exception {
        var configuration = new MybatisConfiguration();
        configuration.addMapper(PaymentOrderMapper.class);
        configuration.addMapper(PaymentRouteMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(configuration);
        var session = new SqlSessionTemplate(factory.getObject());
        var repository = new MybatisPlusPaymentRepository(session.getMapper(PaymentOrderMapper.class),
                session.getMapper(PaymentRouteMapper.class));
        var idempotency = new IdempotencyService(new InMemoryIdempotencyRepository(), java.time.Clock.systemUTC(),
                java.time.Duration.ofSeconds(30), java.time.Duration.ofDays(1));
        return new PaymentService(repository, settlement(db), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(1), orders, mock(PaymentCallbackVerifier.class),
                mock(PaymentCallbackReplayGuard.class), channel, ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                BusinessMetrics.noop(), identity, risk, idempotency, routes,
                new PaymentTransactions(new DataSourceTransactionManager(db), null, 5, "jdbc"));
    }
}
