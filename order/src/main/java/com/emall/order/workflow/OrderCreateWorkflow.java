package com.emall.order.workflow;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.trust.ClientTrustContext;
import com.emall.common.trust.RiskEvaluationRequest;
import com.emall.common.trust.RiskGuard;
import com.emall.common.trust.RiskScene;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientContext;
import com.emall.order.domain.OrderStatus;
import com.emall.order.integration.InventoryClient;
import com.emall.order.integration.InventoryClient.InventoryReservation;
import com.emall.order.integration.InventoryClient.ReserveInventoryRequest;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.order.repository.OrderRepository;
import com.emall.order.saga.OrderCreateSaga;
import com.emall.order.saga.OrderSagaCoordinator;
import com.emall.order.saga.OrderSagaStage;
import com.emall.order.transaction.OrderLocalTransaction;
import java.math.BigDecimal;
import java.time.Instant;

public class OrderCreateWorkflow {
    private final OrderRepository orderRepository;
    private final OutboxRepository outboxRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final InventoryClient inventoryClient;
    private final ProductQuoteClient productQuoteClient;
    private final BusinessMetrics businessMetrics;
    private final RiskGuard riskGuard;
    private final OrderSagaCoordinator sagaCoordinator;
    private final OrderLocalTransaction localTransaction;

    public OrderCreateWorkflow(OrderRepository orderRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator, InventoryClient inventoryClient, ProductQuoteClient productQuoteClient,
            BusinessMetrics businessMetrics, RiskGuard riskGuard, OrderSagaCoordinator sagaCoordinator,
            OrderLocalTransaction localTransaction) {
        this.orderRepository = orderRepository;
        this.outboxRepository = outboxRepository;
        this.idGenerator = idGenerator;
        this.inventoryClient = inventoryClient;
        this.productQuoteClient = productQuoteClient;
        this.businessMetrics = businessMetrics;
        this.riskGuard = riskGuard;
        this.sagaCoordinator = sagaCoordinator;
        this.localTransaction = localTransaction;
    }

    public Order create(String requestId, long userId, long skuId, int quantity, OrderClientContext clientContext,
            ClientTrustContext trustContext) {
        long proposedOrderId = idGenerator.nextId();
        OrderCreateSaga saga =
                sagaCoordinator.start(proposedOrderId, requestId, proposedOrderId, userId, skuId, quantity);
        long orderId = saga.orderId();
        try {
            PriceQuoteView priceQuote = productQuoteClient.quote(skuId, quantity);
            riskGuard.check(new RiskEvaluationRequest(RiskScene.ORDER_CREATE, trustContext.subjectId(userId),
                    trustContext.deviceId(), trustContext.sourceIp(), priceQuote.subtotal(), quantity));
            saga = sagaCoordinator.advance(saga, OrderSagaStage.VALIDATED, null, requestId);
            saga = sagaCoordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVING, null, requestId);
            var request = new ReserveInventoryRequest(requestId, skuId, quantity);
            InventoryReservation reservation = request.correlate(inventoryClient.reserve(request));
            if (reservation.reserved()) {
                saga = sagaCoordinator.advance(saga, OrderSagaStage.INVENTORY_RESERVED, null, requestId);
            }
            if (reservation.released()) {
                saga = sagaCoordinator.advance(saga, OrderSagaStage.RESOURCES_RELEASED, "", requestId);
            }
            Instant now = Instant.now();
            OrderStatus status = reservation.reserved()
                    ? OrderStatus.CREATED
                    : reservation.released() ? OrderStatus.CANCELLED : OrderStatus.PENDING_RETRY;
            String reason = reservation.reserved()
                    ? null
                    : reservation.released() ? reservation.reason() : "inventory reserve pending";
            OrderCreateSaga expected = saga;
            CommittedOrder committed = localTransaction.execute("create", () -> {
                // The versioned write fences compensation until the order and outbox commit.
                OrderCreateSaga persisted =
                        sagaCoordinator.advance(expected, OrderSagaStage.ORDER_PERSISTED, null, requestId);
                Order saved = orderRepository.save(new Order(orderId, requestId, userId, skuId, quantity,
                        clientContext.clientType(), clientContext.deviceId(), clientContext.channel(),
                        priceQuote.unitPrice(), priceQuote.subtotal(), BigDecimal.ZERO, priceQuote.subtotal(),
                        priceQuote.currency(), priceQuote.priceVersion(), null, requestId, status, reason, now, now));
                orderRepository.saveRoute(saved.orderId(), saved.requestId(), saved.userId());
                if (saved.status() == OrderStatus.CREATED) {
                    appendEvent(saved, EventTypes.ORDER_CREATED);
                } else if (saved.status() == OrderStatus.CANCELLED) {
                    appendEvent(saved, EventTypes.ORDER_CANCELLED);
                }
                return new CommittedOrder(saved, persisted);
            });
            Order order = committed.order();
            if (order.status() == OrderStatus.CREATED) {
                businessMetrics.increment(BusinessMetricNames.ORDER_CREATED, "client_type", order.clientType().name(),
                        "channel", order.channel());
            } else if (order.status() == OrderStatus.PENDING_RETRY) {
                businessMetrics.increment(BusinessMetricNames.ORDER_PENDING_RETRY, "reason",
                        reason == null ? "unknown" : reason);
            }
            sagaCoordinator.completeAfterCommit(committed.saga());
            return order;
        } catch (RuntimeException ex) {
            sagaCoordinator.compensateAfterRollback(saga, ex.getClass().getSimpleName() + ": " + ex.getMessage());
            throw ex;
        }
    }

    private record CommittedOrder(Order order, OrderCreateSaga saga) {
    }

    private void appendEvent(Order order, String eventType) {
        outboxRepository.save(OutboxEvent.create("order-event-" + idGenerator.nextId(), "Order",
                String.valueOf(order.orderId()), eventType, "order", "0.1.0",
                new OrderEventPayload(order.orderId(), order.userId(), order.skuId(), order.quantity(),
                        order.clientType().name(), order.deviceId(), order.channel(), order.unitPrice(),
                        order.subtotalAmount(), order.discountAmount(), order.payableAmount(), order.currency(),
                        order.priceVersion(), order.couponId(), order.inventoryReservationId(),
                        order.status().name())));
    }

}
