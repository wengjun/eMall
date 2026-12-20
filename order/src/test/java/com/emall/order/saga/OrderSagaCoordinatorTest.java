package com.emall.order.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.order.integration.InventoryClient;
import com.emall.order.repository.InMemoryOrderRepository;
import org.junit.jupiter.api.BeforeEach;
import com.emall.order.transaction.OrderLocalTransaction;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.common.rpc.PriceQuoteView;
import java.math.BigDecimal;
import java.time.Instant;
import com.emall.order.repository.InMemoryOutboxRepository;
import com.emall.order.workflow.OrderCreateWorkflow;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.trust.RiskGuard;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientContext;
import com.emall.order.domain.OrderClientType;
import com.emall.order.domain.OrderStatus;
import com.emall.common.trust.ClientTrustContext;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

class OrderSagaCoordinatorTest {
    private final InMemoryOrderSagaRepository repository = new InMemoryOrderSagaRepository();
    private final InventoryClient inventoryClient = mock(InventoryClient.class);
    private final InMemoryOrderRepository orders = new InMemoryOrderRepository();
    private final OrderSagaCoordinator coordinator = new OrderSagaCoordinator(new OrderSagaStateService(repository),
            orders, inventoryClient, ShardRoutingOperations.noop());

    @Test
    void aConcurrentInsertCannotReturnAnotherUsersSaga() {
        var state = mock(OrderSagaStateService.class);
        var competing = OrderCreateSaga.start(8, "raced", 9, 10, 11, 1, Instant.now());
        when(state.save(any())).thenReturn(competing);
        var first = new OrderSagaCoordinator(state, orders, inventoryClient, ShardRoutingOperations.noop());
        assertThatThrownBy(() -> first.start(1, "raced", 2, 3, 11, 1))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
    }

    @Test
    void wrongReleaseQuantityCannotCloseAnUncertainReservation() {
        var quotes = mock(ProductQuoteClient.class);
        when(quotes.quote(3001, 3)).thenReturn(
                new PriceQuoteView(3001, BigDecimal.ONE, 3, BigDecimal.valueOf(3), "CNY", 1, Instant.now()));
        when(inventoryClient.reserve(new InventoryClient.ReserveInventoryRequest("lost", 3001, 3)))
                .thenThrow(new IllegalStateException("reply lost"));
        var workflow = new OrderCreateWorkflow(orders, new InMemoryOutboxRepository(), new SnowflakeIdGenerator(1),
                inventoryClient, quotes, BusinessMetrics.noop(), RiskGuard.noop(), coordinator,
                OrderLocalTransaction.direct());
        assertThatThrownBy(() -> workflow.create("lost", 7, 3001, 3, OrderClientContext.webDefault(),
                ClientTrustContext.anonymous())).hasMessage("reply lost");
        var pending = repository.findByRequestId("lost").orElseThrow();
        assertThat(pending.status()).isNotEqualTo(OrderSagaStatus.COMPENSATED);
        assertThat(pending.nextRetryAt()).isNotNull();
        when(inventoryClient.cancelReservation("lost", 3001, 3)).thenReturn(
                new InventoryClient.InventoryReservation("lost", 3001, 3, "RELEASED", null, null, null, null));
        coordinator.recover(pending);
        assertThat(repository.findByRequestId("lost").orElseThrow().status()).isEqualTo(OrderSagaStatus.COMPENSATED);
    }

    @Test
    void recoveryBetweenReservationAndLocalCommitFencesTheOrderAndOutbox() {
        String key = "request-1";
        var tx = mock(OrderLocalTransaction.class);
        when(tx.execute(eq("create"), any())).thenAnswer(invocation -> {
            coordinator.recover(repository.findByRequestId(key).orElseThrow());
            return invocation.<Supplier<?>>getArgument(1).get();
        });
        var quotes = mock(ProductQuoteClient.class);
        when(quotes.quote(3001, 1))
                .thenReturn(new PriceQuoteView(3001, BigDecimal.ONE, 1, BigDecimal.ONE, "CNY", 1, Instant.now()));
        when(inventoryClient.reserve(new InventoryClient.ReserveInventoryRequest(key, 3001, 1)))
                .thenReturn(new InventoryClient.InventoryReservation(key, 3001, 1, "RESERVED", null, null, null, null));
        var events = new InMemoryOutboxRepository();
        var workflow = new OrderCreateWorkflow(orders, events, new SnowflakeIdGenerator(1), inventoryClient, quotes,
                BusinessMetrics.noop(), RiskGuard.noop(), coordinator, tx);
        assertThatThrownBy(
                () -> workflow.create(key, 7, 3001, 1, OrderClientContext.webDefault(), ClientTrustContext.anonymous()))
                .isInstanceOf(OrderSagaConcurrencyException.class);
        assertThat(orders.findByRequestId(key)).isEmpty();
        assertThat(events.findPublishable(Instant.now(), 10)).isEmpty();
        assertThat(repository.findByRequestId(key).orElseThrow().status()).isEqualTo(OrderSagaStatus.COMPENSATED);
    }

    @BeforeEach
    void configureIdempotentCompensations() {
        when(inventoryClient.cancelReservation(anyString(), anyLong(), anyInt()))
                .thenAnswer(invocation -> new InventoryClient.InventoryReservation(invocation.getArgument(0),
                        invocation.getArgument(1), 1, "RELEASED", null, null, null, null));
    }

    @Test
    void compensatesUncertainInventoryReservationAfterRollback() {
        OrderCreateSaga saga = coordinator.start(1L, "request-1", 1001L, 2001L, 3001L, 1);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVING, null, "request-1");

        coordinator.compensateAfterRollback(saga, "order transaction rolled back");

        OrderCreateSaga compensated = repository.findByRequestId("request-1").orElseThrow();
        assertThat(compensated.status()).isEqualTo(OrderSagaStatus.COMPENSATED);
        verify(inventoryClient).cancelReservation("request-1", 3001L, 1);
        var stale = saga;
        assertThatThrownBy(() -> coordinator.advance(stale, OrderSagaStage.ORDER_PERSISTED, null, "request-1"))
                .isInstanceOf(OrderSagaConcurrencyException.class);
    }

    @Test
    void retriesFailedCompensationUntilResourcesConverge() {
        when(inventoryClient.cancelReservation("request-2", 3002L, 1))
                .thenThrow(new IllegalStateException("inventory timeout"))
                .thenReturn(new InventoryClient.InventoryReservation("request-2", 3002L, 1, "RELEASED", null, null,
                        null, null));
        OrderCreateSaga saga = coordinator.start(2L, "request-2", 1002L, 2002L, 3002L, 1);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVED, null, "request-2");

        coordinator.compensateAfterRollback(saga, "database failure");
        OrderCreateSaga retryable = repository.findByRequestId("request-2").orElseThrow();
        coordinator.recover(retryable);

        assertThat(repository.findByRequestId("request-2").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.COMPENSATED);
    }

    @Test
    void completesPersistedSagaWithoutCompensationAfterCommit() {
        OrderCreateSaga saga = coordinator.start(3L, "request-3", 1003L, 2003L, 3003L, 1);
        saga = coordinator.advance(saga, OrderSagaStage.ORDER_PERSISTED, null, "request-3");

        coordinator.completeAfterCommit(saga);

        assertThat(repository.findByRequestId("request-3").orElseThrow().status()).isEqualTo(OrderSagaStatus.COMPLETED);
        verify(inventoryClient, never()).cancelReservation("request-3", 3003L, 1);
    }

    @Test
    void aMissingCommittedOrderIsNotEvidenceThatTheInventoryCanBeReleased() {
        var saga = coordinator.start(11, "committed", 21, 31, 41, 2);
        var prepared = coordinator.advance(saga, OrderSagaStage.ORDER_PERSISTED, null, "committed");

        coordinator.recover(prepared);
        var review = repository.findByRequestId("committed").orElseThrow();
        assertThat(review.status()).isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        assertThat(review.nextRetryAt()).isNull();
        coordinator.recover(review);
        assertThat(repository.findByRequestId("committed")).contains(review);
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    @Test
    void recoveryChecksOrderIdSkuQuantityAndReservationBeforeClosingTheSaga() {
        for (int mismatch = 0; mismatch <= 4; mismatch++) {
            String key = "proof-" + mismatch;
            long orderId = 30 + mismatch;
            var saga = coordinator.start(20 + mismatch, key, orderId, 40, 50, 2);
            var prepared = coordinator.advance(saga, OrderSagaStage.ORDER_PERSISTED, null, key);
            orders.save(persistedOrder(mismatch == 1 ? 600 : orderId, key, mismatch == 2 ? 51 : 50,
                    mismatch == 3 ? 1 : 2, mismatch == 4 ? "other" : key));

            coordinator.recover(prepared);
            var result = repository.findByRequestId(key).orElseThrow();
            assertThat(result.status()).as("mismatch %s", mismatch)
                    .isEqualTo(mismatch == 0 ? OrderSagaStatus.COMPLETED : OrderSagaStatus.MANUAL_REVIEW);
            assertThat(result.nextRetryAt()).isNull();
        }
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    @Test
    void aDifferentCommittedOrderWithTheSameRequestBlocksCompensation() {
        var saga = coordinator.start(30, "collision", 61, 40, 50, 2);
        var held = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVED, null, "collision");
        orders.save(persistedOrder(62, "collision", 50, 2, "collision"));

        coordinator.compensateAfterRollback(held, "lost commit response");
        assertThat(repository.findByRequestId("collision").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    @Test
    void damagedSagaCannotCancelAnUnrelatedHoldWithTheSameSkuAndQuantity() {
        var saga = coordinator.start(31, "damaged", 71, 40, 50, 2);
        var held = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVED, null, "other-reservation");

        coordinator.recover(held);
        assertThat(repository.findByRequestId("damaged").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    private Order persistedOrder(long id, String request, long sku, int quantity, String reservation) {
        Instant now = Instant.now();
        BigDecimal value = BigDecimal.valueOf(quantity);
        return new Order(id, request, 40, sku, quantity, OrderClientType.WEB, "browser", "web", BigDecimal.ONE, value,
                BigDecimal.ZERO, value, "CNY", 1, null, reservation, OrderStatus.CREATED, null, now, now);
    }

    @Test
    void skipsRemoteCompensationBeforeAnyReservationWasAttempted() {
        OrderCreateSaga saga = coordinator.start(4L, "request-4", 1004L, 2004L, 3004L, 1);

        coordinator.compensateAfterRollback(saga, "validation failure");

        assertThat(repository.findByRequestId("request-4").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.COMPENSATED);
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong(), anyInt());
    }

    @Test
    void quarantinesLegacyCouponWithoutReleasingInventory() {
        OrderCreateSaga saga = coordinator.start(5L, "request-5", 1005L, 2005L, 3005L, 1);
        saga = coordinator.advance(saga, OrderSagaStage.COUPON_RESERVING, "coupon-5", "request-5");

        coordinator.compensateAfterRollback(saga, "coupon response timeout");

        assertThat(repository.findByRequestId("request-5").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient, never()).cancelReservation("request-5", 3005L, 1);
    }

    @Test
    void reusesOriginalOrderIdWhenRetryingACompensatedRequest() {
        OrderCreateSaga original = coordinator.start(6L, "request-6", 1006L, 2006L, 3006L, 1);
        coordinator.compensateAfterRollback(original, "transient failure");

        OrderCreateSaga restarted = coordinator.start(7L, "request-6", 1007L, 2006L, 3006L, 1);

        assertThat(restarted.orderId()).isEqualTo(1006L);
        assertThat(restarted.status()).isEqualTo(OrderSagaStatus.RUNNING);
        assertThat(restarted.stage()).isEqualTo(OrderSagaStage.STARTED);
    }

    @Test
    void doesNotBlindlyReleaseInventoryWhenReservationStateCannotBeConfirmed() {
        OrderCreateSaga saga = coordinator.start(7L, "request-7", 1007L, 2007L, 3007L, 1);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVING, null, "request-7");
        when(inventoryClient.cancelReservation("request-7", 3007L, 1))
                .thenThrow(new IllegalStateException("query timeout"));

        coordinator.compensateAfterRollback(saga, "reserve response timeout");

        assertThat(repository.findByRequestId("request-7").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient).cancelReservation("request-7", 3007L, 1);
    }
}
