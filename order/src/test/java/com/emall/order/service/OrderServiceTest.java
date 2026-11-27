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
import com.emall.order.integration.MarketingClient;
import com.emall.order.integration.MarketingClient.CouponReservation;
import com.emall.order.integration.MarketingClient.PromotionQuote;
import com.emall.order.integration.PricingClient;
import com.emall.order.integration.PricingClient.PriceQuote;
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
            new SnowflakeIdGenerator(3), inventoryClient, new FakePricingClient(), new FakeMarketingClient());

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
        assertThat(paid.payableAmount()).isEqualByComparingTo("190.00");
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
    void shouldReleaseCouponAndCreatePendingRetryWhenInventoryReserveFails() {
        FakeInventoryClient failingInventoryClient = new FakeInventoryClient();
        failingInventoryClient.reserveStatus = "UNAVAILABLE";
        FakeMarketingClient marketingClient = new FakeMarketingClient();
        OrderService service = new OrderService(new InMemoryOrderRepository(), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(4), failingInventoryClient, new FakePricingClient(), marketingClient);

        Order created = service.create("pending-request-001", 70001L, 30001L, 1);

        assertThat(created.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(created.discountAmount()).isZero();
        assertThat(created.couponId()).isNull();
        assertThat(marketingClient.releasedReservationId).isEqualTo("pending-request-001");
    }

    @Test
    void shouldMarkPendingRetryWhenCouponConfirmFails() {
        FakeMarketingClient marketingClient = new FakeMarketingClient();
        marketingClient.confirmSuccessful = false;
        OrderService service = new OrderService(new InMemoryOrderRepository(), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(5), new FakeInventoryClient(), new FakePricingClient(), marketingClient);
        Order created = service.create("coupon-confirm-request-001", 70001L, 30001L, 1);

        Order paid = service.pay(created.orderId());

        assertThat(paid.status()).isEqualTo(OrderStatus.PENDING_RETRY);
        assertThat(paid.failureReason()).isEqualTo("coupon confirm pending");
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
                new SnowflakeIdGenerator(33), inventoryClient, new FakePricingClient(), new FakeMarketingClient(),
                routingOperations, OwnershipGuard.noop(), BusinessMetrics.noop(), IdentityAccessGuard.noop(),
                RiskGuard.noop(), new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(),
                        Duration.ofSeconds(30), Duration.ofDays(1)),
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
        private String confirmedRequestId;
        private String releasedRequestId;
        private String reserveStatus = "RESERVED";
        private String confirmStatus = "CONFIRMED";
        private RuntimeException confirmFailure;
        private RuntimeException releaseFailure;

        private FakeInventoryClient() {
            super(null, null);
        }

        @Override
        public InventoryReservation reserve(ReserveInventoryRequest request) {
            Instant now = Instant.now();
            return new InventoryReservation(request.requestId(), request.skuId(), request.quantity(), reserveStatus,
                    "RESERVED".equals(reserveStatus) ? null : "DOWNSTREAM_UNAVAILABLE", now.plusSeconds(900), now, now);
        }

        @Override
        public InventoryReservation confirm(String requestId) {
            confirmedRequestId = requestId;
            if (confirmFailure != null) {
                throw confirmFailure;
            }
            Instant now = Instant.now();
            return new InventoryReservation(requestId, 30001L, 2, confirmStatus, null, now, now, now);
        }

        @Override
        public InventoryReservation release(String requestId) {
            releasedRequestId = requestId;
            if (releaseFailure != null) {
                throw releaseFailure;
            }
            Instant now = Instant.now();
            return new InventoryReservation(requestId, 30001L, 1, "RELEASED", null, now, now, now);
        }
    }

    private static final class FakePricingClient extends PricingClient {
        private FakePricingClient() {
            super(null);
        }

        @Override
        public PriceQuote quote(long skuId, int quantity) {
            BigDecimal unitPrice = new BigDecimal("100.00");
            return new PriceQuote(skuId, unitPrice, quantity, unitPrice.multiply(BigDecimal.valueOf(quantity)), "CNY",
                    1L, Instant.now());
        }
    }

    private static final class FakeMarketingClient extends MarketingClient {
        private boolean confirmSuccessful = true;
        private String releasedReservationId;

        private FakeMarketingClient() {
            super(null);
        }

        @Override
        public PromotionQuote quote(long userId, BigDecimal orderAmount) {
            return new PromotionQuote(userId, orderAmount, new BigDecimal("10.00"),
                    orderAmount.subtract(new BigDecimal("10.00")), "coupon-001", Instant.now());
        }

        @Override
        public CouponReservation reserveCoupon(String reservationId, long userId, String couponId,
                BigDecimal orderAmount, long orderId) {
            return new CouponReservation(reservationId, userId, couponId, "RESERVED", new BigDecimal("10.00"), orderId,
                    Instant.now(), null);
        }

        @Override
        public boolean confirmCoupon(String reservationId, String couponId, long orderId) {
            return confirmSuccessful;
        }

        @Override
        public boolean releaseCoupon(String reservationId, String couponId, long orderId) {
            releasedReservationId = reservationId;
            return true;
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
