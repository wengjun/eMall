package com.emall.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskGuard;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientContext;
import com.emall.order.domain.OrderClientType;
import com.emall.order.domain.OrderStatus;
import com.emall.order.integration.InventoryClient;
import com.emall.order.integration.InventoryClient.InventoryReservation;
import com.emall.order.integration.InventoryClient.ReserveInventoryRequest;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.order.repository.InMemoryOrderRepository;
import com.emall.order.repository.InMemoryOutboxRepository;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

class OrderServiceTest {
    private final InMemoryOutboxRepository outboxRepository = new InMemoryOutboxRepository();
    private final FakeInventoryClient inventoryClient = new FakeInventoryClient();
    private final OrderService orderService = new OrderService(new InMemoryOrderRepository(), outboxRepository,
            new SnowflakeIdGenerator(3), inventoryClient, new FakeProductQuoteClient());

    @Test
    void orchestrationEntryPointsMustNotOpenDatabaseTransactions() {
        List<String> orchestrationMethods = List.of("create", "pay", "cancel", "retryPending");

        assertThat(Arrays.stream(OrderService.class.getDeclaredMethods())
                .filter(method -> orchestrationMethods.contains(method.getName())))
                .allSatisfy(method -> assertThat(method.getAnnotation(Transactional.class)).as(method.toGenericString())
                        .isNull());
    }

    @Test
    void shouldCreateAndPayOrderWithDownstreamClients() {
        Order created = orderService.create("order-request-001", 70001L, 30001L, 2);
        Order duplicate = orderService.create("order-request-001", 70001L, 30001L, 2);
        Order paid = orderService.pay(created.orderId());

        assertThat(duplicate.orderId()).isEqualTo(created.orderId());
        assertThat(created.clientType()).isEqualTo(OrderClientType.WEB);
        assertThat(created.deviceId()).isEqualTo(OrderClientContext.UNKNOWN_DEVICE);
        assertThat(created.channel()).isEqualTo(OrderClientContext.DIRECT_CHANNEL);
        assertThat(created.status()).isEqualTo(OrderStatus.CREATED);
        assertThat(paid.status()).isEqualTo(OrderStatus.PAID);
        assertThat(paid.payableAmount()).isEqualByComparingTo("200.00");
        assertThat(orderService.paymentSnapshot(created.orderId()).payableAmount()).isEqualByComparingTo("200.00");
        assertThat(inventoryClient.confirmedRequestId).isEqualTo(created.inventoryReservationId());
        List<OutboxEvent> events = drainOutbox();
        assertThat(events).hasSize(2).extracting(OutboxEvent::aggregateVersion).containsExactly(1L, 2L);
        assertThat(events).extracting(event -> event.payload().get("clientType")).containsOnly("WEB");
        assertThat(events).extracting(event -> event.payload().get("deviceId"))
                .containsOnly(OrderClientContext.UNKNOWN_DEVICE);
    }

    @Test
    void shouldCreateAppOrderWithClientTypeInEventPayload() {
        OrderClientContext context = OrderClientContext.of(OrderClientType.APP, "ios-device-001", "ios-app");
        Order created = orderService.create("app-order-request-001", 70001L, 30001L, 1, context);

        assertThat(created.clientType()).isEqualTo(OrderClientType.APP);
        assertThat(created.deviceId()).isEqualTo("ios-device-001");
        assertThat(created.channel()).isEqualTo("ios-app");
        assertThat(outboxRepository.findPublishable(Instant.now(), 10))
                .anySatisfy(event -> assertThat(event.payload()).containsEntry("clientType", "APP")
                        .containsEntry("deviceId", "ios-device-001").containsEntry("channel", "ios-app"));
    }

    @Test
    void cancelsInsteadOfRetryingPaymentForeverOnceTheReservationIsReleased() {
        Order created = orderService.create("expired-reservation", 70001L, 30001L, 1);
        inventoryClient.confirmStatus = "RELEASED";
        assertThat(orderService.pay(created.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).doesNotContain("order.paid");
    }

    @Test
    void shouldCancelCreatedOrderAndReleaseInventoryReservation() {
        Order created = orderService.create("cancel-request-001", 70001L, 30001L, 1);

        Order cancelled = orderService.cancel(created.orderId());

        assertThat(cancelled.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(inventoryClient.releasedRequestId).isEqualTo(created.inventoryReservationId());
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).contains("order.created", "order.cancelled");
    }

    @Test
    void cancellingAnUncertainReservationRequiresAnAcknowledgmentForTheSameSku() {
        inventoryClient.reserveStatus = "UNAVAILABLE";
        Order order = orderService.create("cancel-before-reserve", 7L, 3L, 1);
        inventoryClient.cancelResponseSku = 4L;
        assertThat(orderService.cancel(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(drainOutbox()).isEmpty();

        inventoryClient.cancelResponseSku = null;
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(orderService.cancel(order.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.cancelled");
    }

    @Test
    void mismatchedReserveRepliesCannotCreateAnOrderOrCancelAnotherReservation() {
        inventoryClient.replyOverride = reply("other", 3, 2, "RESERVED");
        Order order = orderService.create("own", 7L, 3L, 2);
        assertThat(order.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(order.inventoryReservationId()).isEqualTo("own");
        inventoryClient.replyOverride = reply("own", 4, 2, "REJECTED");
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        inventoryClient.replyOverride = reply("own", 3, 1, "RESERVED");
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(inventoryClient.releasedRequestId).isNull();
        assertThat(drainOutbox()).isEmpty();

        inventoryClient.replyOverride = null;
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.CREATED);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.created");
    }

    @Test
    void onlyTheBoundReservationMayConfirmOrInvalidateAPayment() {
        Order order = orderService.create("payment", 7L, 3L, 2);
        inventoryClient.replyOverride = reply("other", 3, 2, "CONFIRMED");
        assertThat(orderService.pay(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        inventoryClient.replyOverride = reply("payment", 4, 2, "RELEASED");
        assertThat(orderService.retryPending(order.orderId()).failureReason()).isEqualTo("payment confirm pending");
        inventoryClient.replyOverride = reply("payment", 3, 1, "CONFIRMED");
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(inventoryClient.releasedRequestId).isNull();
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.created");

        inventoryClient.replyOverride = null;
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.paid");
    }

    @Test
    void mismatchedReleaseDoesNotAuthorizeCancellationButAPreReserveFenceDoes() {
        inventoryClient.reserveStatus = "UNAVAILABLE";
        Order order = orderService.create("cancel", 7L, 3L, 2);
        inventoryClient.replyOverride = reply("cancel", 3, 1, "RELEASED");
        assertThat(orderService.cancel(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        inventoryClient.replyOverride = reply("cancel", 3, 0, "RELEASED");
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(drainOutbox()).isEmpty();
        inventoryClient.replyOverride =
                new InventoryReservation("cancel", 3, 0, "RELEASED", "CANCELLED_BEFORE_RESERVE", null, null, null);
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.cancelled");
    }

    private static InventoryReservation reply(String requestId, long skuId, int quantity, String status) {
        return new InventoryReservation(requestId, skuId, quantity, status, null, null, null, null);
    }

    @Test
    void finalInventoryDenialCancelsExactlyOnceEvenWhenReasonLooksTransient() {
        inventoryClient.reserveStatus = "REJECTED";
        var order = orderService.create("out-of-stock", 7L, 3L, 1);
        assertThat(order.status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(orderService.create("out-of-stock", 7L, 3L, 1).orderId()).isEqualTo(order.orderId());
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.cancelled");
    }

    @Test
    void uncertainReservationBecomesTerminalWhenRecoveryReceivesDenial() {
        inventoryClient.reserveStatus = "UNAVAILABLE";
        var order = orderService.create("unknown-reservation", 7L, 3L, 1);
        assertThat(order.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        inventoryClient.reserveStatus = "REJECTED";
        assertThat(orderService.retryPending(order.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.cancelled");
    }

    @Test
    void shouldKeepTheQuotedAmountWhenInventoryReserveIsUncertain() {
        FakeInventoryClient failingInventoryClient = new FakeInventoryClient();
        failingInventoryClient.reserveStatus = "UNAVAILABLE";
        OrderService service = new OrderService(new InMemoryOrderRepository(), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(4), failingInventoryClient, new FakeProductQuoteClient());

        Order created = service.create("pending-request-001", 70001L, 30001L, 1);

        assertThat(created.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(created.discountAmount()).isZero();
        assertThat(created.couponId()).isNull();
        assertThat(created.payableAmount()).isEqualByComparingTo("100.00");
    }

    @Test
    void repricingAProductAffectsNewOrdersButNotReplaysOrPaymentSnapshots() {
        var catalog = new FakeProductQuoteClient();
        var service = new OrderService(new InMemoryOrderRepository(), outboxRepository, new SnowflakeIdGenerator(5),
                inventoryClient, catalog);
        var first = service.create("before-reprice", 7, 3, 2);
        catalog.unitPrice = new BigDecimal("80.00");
        assertThat(service.create("before-reprice", 7, 3, 2).orderId()).isEqualTo(first.orderId());
        assertThat(service.paymentSnapshot(first.orderId()).payableAmount()).isEqualByComparingTo("200.00");
        assertThat(service.create("after-reprice", 7, 3, 2).payableAmount()).isEqualByComparingTo("160.00");
    }

    @Test
    void refusesToAdvanceOutstandingLegacyCouponWithoutRepricingIt() {
        var repo = new InMemoryOrderRepository();
        var service = new OrderService(repo, outboxRepository, new SnowflakeIdGenerator(5), inventoryClient,
                new FakeProductQuoteClient());
        var now = Instant.now();
        var old = new Order(11, "old", 7, 3, 1, OrderClientType.WEB, "web", "web", BigDecimal.TEN, BigDecimal.TEN,
                BigDecimal.ONE, new BigDecimal("9.00"), "CNY", 1, "old-coupon", "old", OrderStatus.CREATED, null, now,
                now);
        repo.save(old);
        assertThatThrownBy(() -> service.paymentSnapshot(11)).hasMessageContaining("reconciliation");
        assertThatThrownBy(() -> service.pay(11)).hasMessageContaining("reconciliation");
        assertThatThrownBy(() -> service.cancel(11)).hasMessageContaining("reconciliation");
        assertThat(repo.findById(11)).contains(old);
        assertThat(inventoryClient.confirmedRequestId).isNull();
        assertThat(inventoryClient.releasedRequestId).isNull();
    }

    @Test
    void shouldPersistPaymentIntentWithoutCallingDownstreamAndRecoverIdempotently() {
        Order created = orderService.create("deferred-payment", 70001L, 30001L, 1);

        Order pending = orderService.deferPaymentConfirmation(created.orderId());
        assertThat(orderService.deferPaymentConfirmation(created.orderId())).isEqualTo(pending);
        assertThat(pending.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(inventoryClient.confirmedRequestId).isNull();
        assertThatThrownBy(() -> orderService.cancel(created.orderId())).hasMessageContaining("refund flow");
        assertThat(inventoryClient.releasedRequestId).isNull();

        assertThat(orderService.retryPending(created.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(orderService.pay(created.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(orderService.deferPaymentConfirmation(created.orderId()).status()).isEqualTo(OrderStatus.PAID);
        assertThat(drainOutbox()).extracting(OutboxEvent::eventType).containsExactly("order.created", "order.paid");
    }

    @Test
    void shouldKeepIntentWhenDownstreamThrowsAfterClaimingPayment() {
        Order created = orderService.create("payment-timeout", 70001L, 30001L, 1);
        inventoryClient.confirmFailure = new IllegalStateException("confirmation timed out");

        assertThatThrownBy(() -> orderService.pay(created.orderId())).hasMessageContaining("timed out");
        assertThat(orderService.get(created.orderId()).failureReason()).isEqualTo("payment confirm pending");
        assertThatThrownBy(() -> orderService.cancel(created.orderId())).hasMessageContaining("refund flow");

        inventoryClient.confirmFailure = null;
        assertThat(orderService.retryPending(created.orderId()).status()).isEqualTo(OrderStatus.PAID);
    }

    @Test
    void shouldRejectPaymentWhenCancellationHasAlreadyClaimedOrder() {
        Order created = orderService.create("cancel-timeout", 70001L, 30001L, 1);
        inventoryClient.releaseFailure = new IllegalStateException("release timed out");

        assertThatThrownBy(() -> orderService.cancel(created.orderId())).hasMessageContaining("timed out");
        assertThatThrownBy(() -> orderService.deferPaymentConfirmation(created.orderId()))
                .hasMessageContaining("cannot be paid");
        assertThatThrownBy(() -> orderService.pay(created.orderId())).hasMessageContaining("cannot be paid");
        assertThat(inventoryClient.confirmedRequestId).isNull();

        inventoryClient.releaseFailure = null;
        assertThat(orderService.retryPending(created.orderId()).status()).isEqualTo(OrderStatus.CANCELLED);
    }

    @Test
    void shouldRejectAmbientTransactionsBeforeAnyRemoteWork() {
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try {
            assertThatThrownBy(() -> orderService.create("ambient", 70001L, 30001L, 1))
                    .hasMessageContaining("outside a database transaction");
            assertThatThrownBy(() -> orderService.pay(1L)).hasMessageContaining("outside a database transaction");
            assertThatThrownBy(() -> orderService.cancel(1L)).hasMessageContaining("outside a database transaction");
            assertThatThrownBy(() -> orderService.retryPending(1L))
                    .hasMessageContaining("outside a database transaction");
        } finally {
            TransactionSynchronizationManager.setActualTransactionActive(false);
        }
        assertThat(inventoryClient.confirmedRequestId).isNull();
        assertThat(inventoryClient.releasedRequestId).isNull();
    }

    @Test
    void shouldRejectSameRequestIdWithDifferentCreatePayload() {
        orderService.create("order-request-002", 70001L, 30001L, 1);

        assertThatThrownBy(() -> orderService.create("order-request-002", 70001L, 30002L, 1))
                .hasMessageContaining("idempotency key already used");
    }

    @Test
    void shouldRouteReadsAndWritesWithCreatedOrderUserId() {
        RecordingShardRoutingOperations routingOperations = new RecordingShardRoutingOperations();
        OrderService service = new OrderService(new InMemoryOrderRepository(), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(33), inventoryClient, new FakeProductQuoteClient(), routingOperations,
                OwnershipGuard.noop(), BusinessMetrics.noop(), IdentityAccessGuard.noop(), RiskGuard.noop(),
                new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(), Duration.ofSeconds(30),
                        Duration.ofDays(1)),
                OrderSubmissionGuard.noop());
        Order created = service.create("route-request-001", 70001L, 30001L, 1);

        routingOperations.clear();
        service.get(created.orderId());
        service.pay(created.orderId());

        assertThat(routingOperations.longShardKeys()).containsOnly(70001L);
    }

    private List<OutboxEvent> drainOutbox() {
        List<OutboxEvent> drained = new ArrayList<>();
        Instant now = Instant.now().plusSeconds(1);
        while (true) {
            List<OutboxEvent> claimed =
                    outboxRepository.claimPublishable("order-test", now, Duration.ofSeconds(30), 100);
            if (claimed.isEmpty()) {
                return List.copyOf(drained);
            }
            claimed.forEach(event -> {
                drained.add(event);
                assertThat(outboxRepository.finishClaim(event.claimedBy(), event.published())).isTrue();
            });
        }
    }

    private static final class FakeInventoryClient extends InventoryClient {
        private ReserveInventoryRequest lastReserve;
        private InventoryReservation replyOverride;
        private String confirmedRequestId;
        private String releasedRequestId;
        private Long cancelResponseSku;
        private String reserveStatus = "RESERVED";
        private String confirmStatus = "CONFIRMED";
        private RuntimeException confirmFailure;
        private RuntimeException releaseFailure;

        private FakeInventoryClient() {
            super(null, null);
        }

        @Override
        public InventoryReservation reserve(ReserveInventoryRequest request) {
            lastReserve = request;
            if (replyOverride != null) {
                return replyOverride;
            }
            Instant now = Instant.now();
            return new InventoryReservation(request.requestId(), request.skuId(), request.quantity(), reserveStatus,
                    "RESERVED".equals(reserveStatus) ? null : "DOWNSTREAM_UNAVAILABLE", now.plusSeconds(900), now, now);
        }

        @Override
        public InventoryReservation confirm(String requestId, long skuId, int quantity) {
            confirmedRequestId = requestId;
            if (confirmFailure != null) {
                throw confirmFailure;
            }
            Instant now = Instant.now();
            return replyOverride != null
                    ? replyOverride
                    : new InventoryReservation(requestId, lastReserve.skuId(), lastReserve.quantity(), confirmStatus,
                            null, now, now, now);
        }

        @Override
        public InventoryReservation cancelReservation(String requestId, long skuId, int quantity) {
            releasedRequestId = requestId;
            if (releaseFailure != null) {
                throw releaseFailure;
            }
            Instant now = Instant.now();
            return replyOverride != null
                    ? replyOverride
                    : new InventoryReservation(requestId, cancelResponseSku == null ? skuId : cancelResponseSku,
                            lastReserve.quantity(), "RELEASED", null, now, now, now);
        }
    }

    private static final class FakeProductQuoteClient extends ProductQuoteClient {
        private BigDecimal unitPrice = new BigDecimal("100.00");

        private FakeProductQuoteClient() {
            super(null);
        }

        @Override
        public PriceQuoteView quote(long skuId, int quantity) {
            return new PriceQuoteView(skuId, unitPrice, quantity, unitPrice.multiply(BigDecimal.valueOf(quantity)),
                    "CNY", 1L, Instant.now());
        }
    }

    private static final class RecordingShardRoutingOperations implements ShardRoutingOperations {
        private final List<Long> longShardKeys = new ArrayList<>();

        @Override
        public <T> T execute(String logicalTable, long shardKey, Supplier<T> action) {
            if ("order_record".equals(logicalTable)) {
                longShardKeys.add(shardKey);
            }
            return action.get();
        }

        @Override
        public <T> T execute(String logicalTable, String shardKey, Supplier<T> action) {
            return action.get();
        }

        void clear() {
            longShardKeys.clear();
        }

        List<Long> longShardKeys() {
            return longShardKeys;
        }
    }
}
