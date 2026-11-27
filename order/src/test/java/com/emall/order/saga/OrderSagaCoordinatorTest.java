package com.emall.order.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
import com.emall.order.domain.OrderClientContext;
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
        when(inventoryClient.cancelReservation(anyString(), anyLong()))
                .thenAnswer(invocation -> new InventoryClient.InventoryReservation(invocation.getArgument(0),
                        invocation.getArgument(1), 1, "RELEASED", null, null, null, null));
    }

    @Test
    void compensatesUncertainInventoryReservationAfterRollback() {
        OrderCreateSaga saga = coordinator.start(1L, "request-1", 1001L, 2001L, 3001L);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVING, null, "request-1");

        coordinator.compensateAfterRollback(saga, "order transaction rolled back");

        OrderCreateSaga compensated = repository.findByRequestId("request-1").orElseThrow();
        assertThat(compensated.status()).isEqualTo(OrderSagaStatus.COMPENSATED);
        verify(inventoryClient).cancelReservation("request-1", 3001L);
        var stale = saga;
        assertThatThrownBy(() -> coordinator.advance(stale, OrderSagaStage.ORDER_PERSISTED, null, "request-1"))
                .isInstanceOf(OrderSagaConcurrencyException.class);
    }

    @Test
    void retriesFailedCompensationUntilResourcesConverge() {
        when(inventoryClient.cancelReservation("request-2", 3002L))
                .thenThrow(new IllegalStateException("inventory timeout"))
                .thenReturn(new InventoryClient.InventoryReservation("request-2", 3002L, 1, "RELEASED", null, null,
                        null, null));
        OrderCreateSaga saga = coordinator.start(2L, "request-2", 1002L, 2002L, 3002L);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVED, null, "request-2");

        coordinator.compensateAfterRollback(saga, "database failure");
        OrderCreateSaga retryable = repository.findByRequestId("request-2").orElseThrow();
        coordinator.recover(retryable);

        assertThat(repository.findByRequestId("request-2").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.COMPENSATED);
    }

    @Test
    void completesPersistedSagaWithoutCompensationAfterCommit() {
        OrderCreateSaga saga = coordinator.start(3L, "request-3", 1003L, 2003L, 3003L);
        saga = coordinator.advance(saga, OrderSagaStage.ORDER_PERSISTED, null, "request-3");

        coordinator.completeAfterCommit(saga);

        assertThat(repository.findByRequestId("request-3").orElseThrow().status()).isEqualTo(OrderSagaStatus.COMPLETED);
        verify(inventoryClient, never()).cancelReservation("request-3", 3003L);
    }

    @Test
    void skipsRemoteCompensationBeforeAnyReservationWasAttempted() {
        OrderCreateSaga saga = coordinator.start(4L, "request-4", 1004L, 2004L, 3004L);

        coordinator.compensateAfterRollback(saga, "validation failure");

        assertThat(repository.findByRequestId("request-4").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.COMPENSATED);
        verify(inventoryClient, never()).cancelReservation(anyString(), anyLong());
    }

    @Test
    void quarantinesLegacyCouponWithoutReleasingInventory() {
        OrderCreateSaga saga = coordinator.start(5L, "request-5", 1005L, 2005L, 3005L);
        saga = coordinator.advance(saga, OrderSagaStage.COUPON_RESERVING, "coupon-5", "request-5");

        coordinator.compensateAfterRollback(saga, "coupon response timeout");

        assertThat(repository.findByRequestId("request-5").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient, never()).cancelReservation("request-5", 3005L);
    }

    @Test
    void reusesOriginalOrderIdWhenRetryingACompensatedRequest() {
        OrderCreateSaga original = coordinator.start(6L, "request-6", 1006L, 2006L, 3006L);
        coordinator.compensateAfterRollback(original, "transient failure");

        OrderCreateSaga restarted = coordinator.start(7L, "request-6", 1007L, 2006L, 3006L);

        assertThat(restarted.orderId()).isEqualTo(1006L);
        assertThat(restarted.status()).isEqualTo(OrderSagaStatus.RUNNING);
        assertThat(restarted.stage()).isEqualTo(OrderSagaStage.STARTED);
    }

    @Test
    void doesNotBlindlyReleaseInventoryWhenReservationStateCannotBeConfirmed() {
        OrderCreateSaga saga = coordinator.start(7L, "request-7", 1007L, 2007L, 3007L);
        saga = coordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVING, null, "request-7");
        when(inventoryClient.cancelReservation("request-7", 3007L))
                .thenThrow(new IllegalStateException("query timeout"));

        coordinator.compensateAfterRollback(saga, "reserve response timeout");

        assertThat(repository.findByRequestId("request-7").orElseThrow().status())
                .isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
        verify(inventoryClient).cancelReservation("request-7", 3007L);
    }
}
