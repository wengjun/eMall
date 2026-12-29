package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.event.EventContractException;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.MessageReceiptKey;
import com.emall.common.messaging.MybatisPlusAggregateVersionGuard;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.messaging.ProcessedMessageRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.rpc.OrderPaymentConfirmationCommand;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskGuard;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientType;
import com.emall.order.domain.OrderStatus;
import com.emall.order.integration.InventoryClient;
import com.emall.order.integration.InventoryClient.InventoryReservation;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.order.job.OrderCompensationJob;
import com.emall.order.payment.PaymentBindingFixture;
import com.emall.order.payment.OrderPaymentConfirmationRepository;
import com.emall.order.payment.OrderPaymentConfirmationService;
import com.emall.order.repository.MybatisPlusOrderRepository;
import com.emall.order.repository.MybatisPlusOutboxRepository;
import com.emall.order.repository.OrderMapper;
import com.emall.order.repository.OrderOutboxEventMapper;
import com.emall.order.repository.OrderRouteMapper;
import com.emall.order.saga.OrderSagaCoordinator;
import com.emall.order.service.OrderService;
import com.emall.order.service.OrderSubmissionGuard;
import com.emall.order.transaction.OrderLocalTransaction;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

abstract class PaymentConsumerTransactionContract {
    private static final long ORDER_ID = 90001L;
    private static final long USER_ID = 70001L;
    private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
    private final InventoryClient inventory = mock(InventoryClient.class);
    private final ShardRoutingOperations routing = ShardRoutingOperations.noop();
    private final AtomicBoolean unavailable = new AtomicBoolean();
    private final Clock recoveryClock = Clock.offset(Clock.systemUTC(), Duration.ofSeconds(60));
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager transactionManager;
    private MybatisPlusOrderRepository orders;
    private OutboxRepository outbox;
    private ProcessedMessageRepository processed;
    private AggregateVersionRecordMapper versionMapper;
    private OrderPaymentConfirmationRepository bindings;
    private OrderLocalTransaction localTransaction;
    private OrderService service;

    protected abstract DataSource dataSource();

    @BeforeEach
    void configurePersistence() throws Exception {
        attachPersistence();
        for (String table : List.of("processed_message", "consumed_aggregate_version", "order_record", "outbox_event",
                "outbox_aggregate_sequence", "order_payment_confirmation")) {
            jdbc.update("DELETE FROM " + table);
        }
        Instant now = Instant.now();
        orders.save(new Order(ORDER_ID, "payment-contract", USER_ID, 30001L, 1, OrderClientType.WEB, "browser", "web",
                new BigDecimal("99.00"), new BigDecimal("99.00"), BigDecimal.ZERO, new BigDecimal("99.00"), "CNY", 1L,
                null, "reservation-1", OrderStatus.CREATED, null, now, now));
    }

    final void attachPersistence() throws Exception {
        DataSource dataSource = dataSource();
        jdbc = new JdbcTemplate(dataSource);
        transactionManager = new DataSourceTransactionManager(dataSource);
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.addMapper(OrderMapper.class);
        configuration.addMapper(OrderRouteMapper.class);
        configuration.addMapper(OrderOutboxEventMapper.class);
        configuration.addMapper(ProcessedMessageRecordMapper.class);
        configuration.addMapper(AggregateVersionRecordMapper.class);
        PaymentBindingFixture.register(configuration);
        MybatisSqlSessionFactoryBean factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        orders = spy(new MybatisPlusOrderRepository(session.getMapper(OrderMapper.class),
                session.getMapper(OrderRouteMapper.class)));
        outbox = spy(new MybatisPlusOutboxRepository(session.getMapper(OrderOutboxEventMapper.class), json));
        processed = spy(new MybatisPlusProcessedMessageRepositorySupport(
                session.getMapper(ProcessedMessageRecordMapper.class)) {
        });
        versionMapper = session.getMapper(AggregateVersionRecordMapper.class);
        bindings = PaymentBindingFixture.repository(session);
        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("transactionManager", transactionManager);
        localTransaction = new OrderLocalTransaction(beans.getBeanProvider(PlatformTransactionManager.class),
                beans.getBeanProvider(io.micrometer.core.instrument.MeterRegistry.class), 3);
        when(inventory.confirm(anyString(), anyLong(), anyInt()))
                .thenAnswer(call -> reservation(call.getArgument(0), "CONFIRMED"));
        when(inventory.cancelReservation(anyString(), anyLong(), anyInt()))
                .thenAnswer(call -> reservation(call.getArgument(0), "RELEASED"));
        service = newService();
    }

    final void consumeWithReceiptHook(String payload, Runnable hook) throws Exception {
        doAnswer(call -> {
            call.callRealMethod();
            hook.run();
            return null;
        }).when(processed).markProcessed(any(MessageReceiptKey.class));
        consumer(service).onPaymentEvent(payload);
    }

    final void verifyStateAfterCrash(boolean committed) {
        assertThat(currentOrder().status()).isEqualTo(committed ? OrderStatus.PENDING_RETRY : OrderStatus.CREATED);
        for (String table : List.of("processed_message", "consumed_aggregate_version", "order_payment_confirmation")) {
            assertThat(count(table)).as(table).isEqualTo(committed ? 1 : 0);
        }
        assertThat(count("outbox_event")).isZero();
    }

    final PaymentEventConsumer replacementConsumer() {
        return consumer(newService());
    }

    final void verifyCompensationResult() {
        for (String table : List.of("processed_message", "consumed_aggregate_version", "order_payment_confirmation")) {
            assertThat(count(table)).as(table).isOne();
        }
        assertThat(messageStatus()).isEqualTo("PROCESSED");
        assertThat(runRecovery(newService())).isOne();
        assertThat(runRecovery(newService())).isZero();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        assertThat(count("outbox_event")).isOne();
        verify(inventory, times(1)).confirm("reservation-1", 30001L, 1);
    }

    @Test
    void synchronousConfirmationRollsBackBindingTogetherWithPaymentIntent() throws Exception {
        var rpc = new OrderPaymentConfirmationService(service, bindings, routing, ShardRouteIndex.local(),
                localTransaction, OwnershipGuard.noop());
        AtomicBoolean failOnce = new AtomicBoolean(true);
        doAnswer(call -> {
            var saved = call.callRealMethod();
            if (failOnce.getAndSet(false)) {
                assertThat(saved).isEqualTo(true);
                assertThat(count("order_payment_confirmation")).isOne();
                throw new IllegalStateException("payment intent write aborted");
            }
            return saved;
        }).when(orders).updateStatus(any(Order.class), any(Order.class));
        assertThatThrownBy(() -> rpc.confirm(paymentCommand())).hasMessageContaining("payment intent write aborted");
        assertThat(count("order_payment_confirmation")).isZero();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CREATED);
        assertThat(count("outbox_event")).isZero();
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());

        assertThat(rpc.confirm(paymentCommand())).isTrue();
        consumer(newService()).onPaymentEvent(message());
        assertThat(rpc.confirm(paymentCommand())).isTrue();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        assertThat(count("order_payment_confirmation")).isOne();
        assertThat(count("outbox_event")).isOne();
        verify(inventory, times(1)).confirm("reservation-1", 30001L, 1);
    }

    @Test
    void cancellationWinningDuringSynchronousBindingLeavesNoOrphanPayment() throws Exception {
        var delayed = spy(bindings);
        var bound = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        doAnswer(call -> {
            var result = call.callRealMethod();
            bound.countDown();
            assertThat(cancelled.await(5, TimeUnit.SECONDS)).isTrue();
            return result;
        }).when(delayed).saveIfAbsent(any());
        var rpc = new OrderPaymentConfirmationService(service, delayed, routing, ShardRouteIndex.local(),
                localTransaction, OwnershipGuard.noop());
        var executor = Executors.newSingleThreadExecutor();
        try {
            var payment = executor.submit(() -> rpc.confirm(paymentCommand()));
            assertThat(bound.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(service.cancel(ORDER_ID).status()).isEqualTo(OrderStatus.CANCELLED);
            cancelled.countDown();
            assertThatThrownBy(() -> payment.get(10, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
            assertThat(rpc.confirm(paymentCommand())).isFalse();
            assertThat(count("order_payment_confirmation")).isZero();
            assertThat(count("outbox_event")).isOne();
            verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
            verify(inventory).cancelReservation("reservation-1", 30001L, 1);
        } finally {
            cancelled.countDown();
            executor.shutdownNow();
        }
    }

    private OrderPaymentConfirmationCommand paymentCommand() {
        return new OrderPaymentConfirmationCommand(ORDER_ID, 80001L, new BigDecimal("99.00"), "CNY", "trade-1");
    }

    @Test
    void retainsEveryCentFromIncomingPaymentThroughPublishedOrder() throws Exception {
        var amount = new BigDecimal("90071992547409.91");
        assertThat(jdbc.update(
                "UPDATE order_record SET unit_price=?, subtotal_amount=?, payable_amount=? " + "WHERE order_id=?",
                amount, amount, amount, ORDER_ID)).isOne();
        String wire = message(amount);
        consumer(service).onPaymentEvent(wire);
        consumer(newService()).onPaymentEvent(wire);
        assertThat(jdbc.queryForObject("SELECT paid_amount FROM order_payment_confirmation WHERE order_id=?",
                BigDecimal.class, ORDER_ID)).isEqualByComparingTo(amount);
        assertThat(runRecovery(newService())).isOne();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        assertThat(outbox.findPublishable(Instant.now().plusSeconds(60), 10)).singleElement().satisfies(event -> {
            assertThat(event.eventType()).isEqualTo(EventTypes.ORDER_PAID);
            assertThat(OrderEventPayload.from(event).payableAmount()).isEqualByComparingTo(amount);
        });
        verify(inventory, times(1)).confirm("reservation-1", 30001L, 1);
    }

    @Test
    void refusesAnAmountOneCentAwayEvenWhenDoubleWouldRoundItToTheOrderTotal() throws Exception {
        var expected = new BigDecimal("90071992547409.90");
        assertThat(jdbc.update(
                "UPDATE order_record SET unit_price=?, subtotal_amount=?, payable_amount=? " + "WHERE order_id=?",
                expected, expected, expected, ORDER_ID)).isOne();
        String wire = message(expected.add(new BigDecimal("0.01")));
        assertThatThrownBy(() -> consumer(service).onPaymentEvent(wire)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("does not match order");
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CREATED);
        assertThat(count("order_payment_confirmation")).isZero();
        assertThat(count("consumed_aggregate_version")).isZero();
        assertThat(count("outbox_event")).isZero();
    }

    @Test
    void mismatchedAggregateCannotConsumeTheCorrectPaymentsReceiptOrVersion() throws Exception {
        var wire = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(message());
        wire.put("aggregateType", "Order");
        assertThatThrownBy(() -> consumer(service).onPaymentEvent(wire.toString()))
                .isInstanceOf(EventContractException.class);
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CREATED);
        assertThat(count("order_payment_confirmation")).isZero();
        assertThat(count("processed_message")).isZero();
        assertThat(count("consumed_aggregate_version")).isZero();

        consumer(newService()).onPaymentEvent(message());
        assertThat(messageStatus()).isEqualTo("PROCESSED");
        assertThat(count("order_payment_confirmation")).isOne();
        assertThat(count("consumed_aggregate_version")).isOne();
        assertThat(runRecovery(newService())).isOne();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        verify(inventory).confirm("reservation-1", 30001L, 1);
    }

    @Test
    void commitsIntentAndReceiptThenRecoversAfterConsumerRestart() throws Exception {
        consumer(service).onPaymentEvent(message());
        consumer(newService()).onPaymentEvent(message());

        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(messageStatus()).isEqualTo("PROCESSED");
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());

        assertThat(runRecovery(newService())).isEqualTo(1);
        assertThat(runRecovery(newService())).isZero();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        assertThat(count("outbox_event")).isEqualTo(1);
        verify(inventory, times(1)).confirm("reservation-1", 30001L, 1);
    }

    @Test
    void rollsBackIntentAndVersionWhenReceiptWriteFailsAndAllowsRedelivery() throws Exception {
        AtomicBoolean failOnce = new AtomicBoolean(true);
        doAnswer(call -> {
            call.callRealMethod();
            if (failOnce.getAndSet(false)) {
                throw new IllegalStateException("receipt persistence failed");
            }
            return null;
        }).when(processed).markProcessed(any(MessageReceiptKey.class));

        assertThatThrownBy(() -> consumer(service).onPaymentEvent(message()))
                .hasMessageContaining("receipt persistence failed");
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CREATED);
        assertThat(messageStatus()).isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT shard_owner FROM processed_message", Long.class)).isEqualTo(USER_ID);
        assertThat(count("consumed_aggregate_version")).isZero();
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());

        consumer(newService()).onPaymentEvent(message());
        assertThat(messageStatus()).isEqualTo("PROCESSED");
        assertThat(count("consumed_aggregate_version")).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT shard_owner FROM consumed_aggregate_version", Long.class))
                .isEqualTo(USER_ID);
        runRecovery(newService());
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void retainsDurableIntentDuringOutageAndRejectsCancellation() throws Exception {
        unavailable.set(true);
        consumer(service).onPaymentEvent(message());
        runRecovery(service);

        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThatThrownBy(() -> service.cancel(ORDER_ID)).hasMessageContaining("refund flow");
        verify(inventory, never()).cancelReservation(anyString(), anyLong(), anyInt());
        assertThat(count("outbox_event")).isZero();

        unavailable.set(false);
        assertThat(runRecovery(newService())).isZero();
        makeRetryDue();
        runRecovery(newService());
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void doesNotAcknowledgePaymentForCancelledOrder() {
        service.cancel(ORDER_ID);

        assertThatThrownBy(() -> consumer(service).onPaymentEvent(message())).hasMessageContaining("cannot be paid");
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(messageStatus()).isEqualTo("FAILED");
        assertThat(count("consumed_aggregate_version")).isZero();
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
    }

    @Test
    void stalePendingSnapshotCannotOverwriteNewCancellationDirection() {
        Order initial = currentOrder();
        Order reservePending = initial.markPendingRetry("inventory reserve pending");
        assertThat(orders.updateStatus(initial, reservePending)).isTrue();
        assertThat(orders.updateStatus(reservePending, reservePending.markPendingRetry("inventory release pending")))
                .isTrue();

        assertThat(orders.updateStatus(reservePending, reservePending.markCreated())).isFalse();
        assertThat(currentOrder().failureReason()).isEqualTo("inventory release pending");
    }

    @Test
    void onlyOneDirectionCanCallDownstreamWhenPaymentRacesCancellation() throws Exception {
        var executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch snapshotsReady = new CountDownLatch(2);
        AtomicInteger reads = new AtomicInteger();
        doAnswer(call -> {
            Object snapshot = call.callRealMethod();
            if (reads.getAndIncrement() < 2) {
                snapshotsReady.countDown();
                assertThat(snapshotsReady.await(5, TimeUnit.SECONDS)).isTrue();
            }
            return snapshot;
        }).when(orders).findById(ORDER_ID);
        try {
            var payment = executor.submit(() -> attempt(start, () -> service.pay(ORDER_ID)));
            var cancellation = executor.submit(() -> attempt(start, () -> service.cancel(ORDER_ID)));
            start.countDown();
            assertThat(List.of(payment.get(10, TimeUnit.SECONDS), cancellation.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            if (currentOrder().status() == OrderStatus.PAID) {
                verify(inventory, times(1)).confirm("reservation-1", 30001L, 1);
                verify(inventory, never()).cancelReservation(anyString(), anyLong(), anyInt());
            } else {
                assertThat(currentOrder().status()).isEqualTo(OrderStatus.CANCELLED);
                verify(inventory, times(1)).cancelReservation("reservation-1", 30001L, 1);
                verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
            }
            assertThat(count("outbox_event")).isEqualTo(1);
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void rollsBackPaidStateAndOutboxTogetherThenRetriesSafely() throws Exception {
        consumer(service).onPaymentEvent(message());
        AtomicBoolean failOnce = new AtomicBoolean(true);
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (failOnce.getAndSet(false)) {
                throw new IllegalStateException("outbox write failed");
            }
            return result;
        }).when(outbox).save(any(OutboxEvent.class));

        assertThat(runRecovery(service)).isEqualTo(1);
        assertThat(runRecovery(service)).isZero();
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(count("outbox_event")).isZero();
        assertThat(count("outbox_aggregate_sequence")).isZero();

        makeRetryDue();
        runRecovery(newService());
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PAID);
        assertThat(count("outbox_event")).isEqualTo(1);
    }

    @Test
    void rejectsOrchestrationInsideRealDatabaseTransaction() {
        var rpc = new OrderPaymentConfirmationService(service, bindings, routing, ShardRouteIndex.local(),
                localTransaction, OwnershipGuard.noop());
        new TransactionTemplate(transactionManager).executeWithoutResult(status -> {
            assertThatThrownBy(() -> rpc.confirm(paymentCommand()))
                    .hasMessageContaining("outside a database transaction");
            assertThat(count("order_payment_confirmation")).isZero();
            assertThatThrownBy(() -> service.pay(ORDER_ID)).hasMessageContaining("outside a database transaction");
            assertThatThrownBy(() -> service.cancel(ORDER_ID)).hasMessageContaining("outside a database transaction");
            assertThatThrownBy(() -> service.retryPending(ORDER_ID))
                    .hasMessageContaining("outside a database transaction");
        });
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
        verify(inventory, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    private boolean attempt(CountDownLatch start, Supplier<Order> action) throws InterruptedException {
        assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
        try {
            action.get();
            return true;
        } catch (BusinessException conflict) {
            return false;
        }
    }

    private OrderService newService() {
        return newService(ShardRouteIndex.local());
    }

    private OrderService newService(ShardRouteIndex routes) {
        return new OrderService(orders, outbox, new SnowflakeIdGenerator(3), inventory, mock(ProductQuoteClient.class),
                routing, OwnershipGuard.noop(), BusinessMetrics.noop(), IdentityAccessGuard.noop(), RiskGuard.noop(),
                new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(), Duration.ofSeconds(30),
                        Duration.ofDays(1)),
                OrderSubmissionGuard.noop(), routes, OrderSagaCoordinator.local(orders, inventory), localTransaction);
    }

    private PaymentEventConsumer consumer(OrderService target) {
        ShardRouteIndex routes = mock(ShardRouteIndex.class);
        when(routes.ownerBeforeMutation(eq("order-id"), eq(Long.toString(ORDER_ID)), any())).thenAnswer(call -> {
            assertOutsideTransaction();
            return USER_ID;
        });
        return consumer(target, routes);
    }

    private PaymentEventConsumer consumer(OrderService target, ShardRouteIndex routes) {
        OwnershipGuard ownership = mock(OwnershipGuard.class);
        when(ownership.checkWrite("order", USER_ID)).thenAnswer(call -> {
            assertOutsideTransaction();
            return null;
        });
        var confirmation =
                new OrderPaymentConfirmationService(target, bindings, routing, routes, localTransaction, ownership);
        return new PaymentEventConsumer(json, confirmation, BusinessMetrics.noop(), processed, 4, transactionManager,
                routing, routes, new MybatisPlusAggregateVersionGuard(versionMapper), ownership, 3);
    }

    @Test
    void localRestartReplaysTheOriginalReceiptWithoutRebindingTheOrder() throws Exception {
        var warm = ShardRouteIndex.local();
        warm.bindUnique("order-id", Long.toString(ORDER_ID), USER_ID);
        String event = message();
        consumer(newService(warm), warm).onPaymentEvent(event);

        var cold = ShardRouteIndex.local();
        consumer(newService(cold), cold).onPaymentEvent(event);

        assertThat(jdbc.queryForObject("SELECT shard_owner FROM processed_message", Long.class)).isEqualTo(USER_ID);
        assertThat(jdbc.queryForObject("SELECT shard_owner FROM consumed_aggregate_version", Long.class))
                .isEqualTo(USER_ID);
        assertThat(count("order_payment_confirmation")).isOne();
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
    }

    @Test
    void cachedOrderHintCannotAuthorizeMutationsOrAcknowledgePayment() throws Exception {
        var routes = com.emall.testsupport.StaleRouteHint.withCachedOwner(USER_ID + 1);
        var ordersWithHint = newService(routes);
        var listener = consumer(ordersWithHint, routes);
        var rpc = new OrderPaymentConfirmationService(ordersWithHint, bindings, routing, routes, localTransaction,
                OwnershipGuard.noop());
        var command = new com.emall.common.rpc.OrderPaymentConfirmationCommand(ORDER_ID, 989L, new BigDecimal("99.00"),
                "CNY", "route-proof");
        assertThat(routes.resolveRequired("order-id", Long.toString(ORDER_ID), ORDER_ID)).isEqualTo(USER_ID + 1);
        assertThatThrownBy(() -> ordersWithHint.get(ORDER_ID)).hasMessageContaining("global shard route");
        for (var mutation : List.<ThrowingCallable>of(() -> listener.onPaymentEvent(message()),
                () -> rpc.confirm(command), () -> ordersWithHint.paymentSnapshot(ORDER_ID),
                () -> ordersWithHint.pay(ORDER_ID), () -> ordersWithHint.cancel(ORDER_ID),
                () -> ordersWithHint.retryPending(ORDER_ID))) {
            assertThatThrownBy(mutation).isInstanceOf(BusinessException.class)
                    .hasMessageContaining("global shard route");
        }
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.CREATED);
        for (String table : List.of("processed_message", "consumed_aggregate_version", "order_payment_confirmation",
                "outbox_event")) {
            assertThat(count(table)).as(table).isZero();
        }
        verify(inventory, never()).confirm(anyString(), anyLong(), anyInt());
        routes.bindUnique("order-id", Long.toString(ORDER_ID), USER_ID);
        assertThat(ordersWithHint.get(ORDER_ID).userId()).isEqualTo(USER_ID);
        listener.onPaymentEvent(message());
        listener.onPaymentEvent(message());
        assertThat(currentOrder().status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(count("order_payment_confirmation")).isOne();
        assertThat(count("processed_message")).isOne();
    }

    private void makeRetryDue() {
        jdbc.update("UPDATE order_record SET next_retry_at = '2020-01-01' WHERE order_id = ?", ORDER_ID);
    }

    private int runRecovery(OrderService target) {
        try (var coordinator = new PartitionedShardWorkCoordinator(routing,
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "payment-contract"))) {
            return new OrderCompensationJob(target, coordinator, 1, Duration.ofSeconds(30), recoveryClock)
                    .retryPendingOrders(10);
        }
    }

    private InventoryReservation reservation(String requestId, String status) {
        assertOutsideTransaction();
        if (unavailable.get()) {
            return null;
        }
        Instant now = Instant.now();
        return new InventoryReservation(requestId, 30001L, 1, status, null, now.plusSeconds(900), now, now);
    }

    private void assertOutsideTransaction() {
        assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
    }

    private Order currentOrder() {
        return orders.findById(ORDER_ID).orElseThrow();
    }

    private String messageStatus() {
        return jdbc.queryForObject("SELECT status FROM processed_message WHERE message_id = 'payment-contract'",
                String.class);
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    final String message() throws Exception {
        return message(new BigDecimal("99.00"));
    }

    private String message(BigDecimal amount) throws Exception {
        PaymentEventPayload payload =
                new PaymentEventPayload(80001L, ORDER_ID, USER_ID, amount, "SUCCEEDED", "CNY", "trade-1");
        return json.writeValueAsString(OutboxEvent.create("payment-contract", "Payment", "80001",
                EventTypes.PAYMENT_SUCCEEDED, "payment", "1.0.0", payload).withAggregateVersion(1));
    }
}
