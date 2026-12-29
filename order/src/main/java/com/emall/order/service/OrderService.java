package com.emall.order.service;

import com.emall.common.api.ErrorCode;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.idempotency.IdempotencyExecutor;
import com.emall.common.idempotency.IdempotencyKey;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.InMemoryIdempotencyRepository;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.outbox.OutboxRepository;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.rpc.OrderPaymentSnapshot;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.trust.ClientTrustContext;
import com.emall.common.trust.IdentityAccessGuard;
import com.emall.common.trust.RiskEvaluationRequest;
import com.emall.common.trust.RiskGuard;
import com.emall.common.trust.RiskScene;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientContext;
import com.emall.order.domain.OrderClientType;
import com.emall.order.domain.OrderStatus;
import com.emall.order.integration.InventoryClient;
import com.emall.order.integration.InventoryClient.InventoryReservation;
import com.emall.order.integration.InventoryClient.ReserveInventoryRequest;
import com.emall.order.integration.ProductQuoteClient;
import com.emall.order.repository.OrderRepository;
import com.emall.order.repository.CompensationCandidate;
import com.emall.order.saga.OrderSagaCoordinator;
import com.emall.order.transaction.OrderLocalTransaction;
import com.emall.order.workflow.OrderCreateWorkflow;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class OrderService {
    private final OrderRepository orderRepository;
    private final OutboxRepository outboxRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final InventoryClient inventoryClient;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OwnershipGuard ownershipGuard;
    private final BusinessMetrics businessMetrics;
    private final IdentityAccessGuard identityAccessGuard;
    private final RiskGuard riskGuard;
    private final IdempotencyService idempotencyService;
    private final OrderCreateWorkflow orderCreateWorkflow;
    private final OrderSubmissionGuard orderSubmissionGuard;
    private final OrderLocalTransaction localTransaction;

    public OrderService(OrderRepository orderRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator, InventoryClient inventoryClient, ProductQuoteClient productQuoteClient) {
        this(orderRepository, outboxRepository, idGenerator, inventoryClient, productQuoteClient,
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), BusinessMetrics.noop(),
                IdentityAccessGuard.noop(), RiskGuard.noop(), localIdempotencyService(), OrderSubmissionGuard.noop(),
                ShardRouteIndex.local(), OrderSagaCoordinator.local(orderRepository, inventoryClient),
                OrderLocalTransaction.direct());
    }

    public OrderService(OrderRepository orderRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator, InventoryClient inventoryClient, ProductQuoteClient productQuoteClient,
            ShardRoutingOperations shardRoutingOperations, OwnershipGuard ownershipGuard,
            BusinessMetrics businessMetrics, IdentityAccessGuard identityAccessGuard, RiskGuard riskGuard,
            IdempotencyService idempotencyService, OrderSubmissionGuard orderSubmissionGuard) {
        this(orderRepository, outboxRepository, idGenerator, inventoryClient, productQuoteClient,
                shardRoutingOperations, ownershipGuard, businessMetrics, identityAccessGuard, riskGuard,
                idempotencyService, orderSubmissionGuard, ShardRouteIndex.local(),
                OrderSagaCoordinator.local(orderRepository, inventoryClient), OrderLocalTransaction.direct());
    }

    @Autowired
    public OrderService(OrderRepository orderRepository, OutboxRepository outboxRepository,
            SnowflakeIdGenerator idGenerator, InventoryClient inventoryClient, ProductQuoteClient productQuoteClient,
            ShardRoutingOperations shardRoutingOperations, OwnershipGuard ownershipGuard,
            BusinessMetrics businessMetrics, IdentityAccessGuard identityAccessGuard, RiskGuard riskGuard,
            IdempotencyService idempotencyService, OrderSubmissionGuard orderSubmissionGuard,
            ShardRouteIndex shardRouteIndex, OrderSagaCoordinator sagaCoordinator,
            OrderLocalTransaction localTransaction) {
        this.orderRepository = orderRepository;
        this.outboxRepository = outboxRepository;
        this.idGenerator = idGenerator;
        this.inventoryClient = inventoryClient;
        this.shardRoutingOperations = shardRoutingOperations;
        this.shardRouteIndex = shardRouteIndex;
        this.ownershipGuard = ownershipGuard;
        this.businessMetrics = businessMetrics;
        this.identityAccessGuard = identityAccessGuard;
        this.riskGuard = riskGuard;
        this.idempotencyService = idempotencyService;
        this.orderSubmissionGuard = orderSubmissionGuard;
        this.localTransaction = localTransaction;
        this.orderCreateWorkflow = new OrderCreateWorkflow(orderRepository, outboxRepository, idGenerator,
                inventoryClient, productQuoteClient, businessMetrics, riskGuard, sagaCoordinator, localTransaction);
    }

    public Order create(String requestId, long userId, long skuId, int quantity) {
        return create(requestId, userId, skuId, quantity, OrderClientContext.webDefault());
    }

    public Order create(String requestId, long userId, long skuId, int quantity, OrderClientType clientType) {
        return create(requestId, userId, skuId, quantity, OrderClientContext.of(clientType,
                OrderClientContext.UNKNOWN_DEVICE, OrderClientContext.DIRECT_CHANNEL));
    }

    public Order create(String requestId, long userId, long skuId, int quantity, OrderClientContext clientContext) {
        return create(requestId, userId, skuId, quantity, clientContext, null);
    }

    public Order create(String requestId, long userId, long skuId, int quantity, OrderClientContext clientContext,
            ClientTrustContext trustContext) {
        requireNoAmbientTransaction();
        OrderClientContext safeContext = clientContext == null ? OrderClientContext.webDefault() : clientContext;
        ClientTrustContext safeTrustContext = normalizeTrustContext(trustContext, userId, safeContext);
        identityAccessGuard.requireAccess(safeTrustContext, userId, "order:create", "user:" + userId);
        orderSubmissionGuard.check(userId);
        IdempotencyKey key = IdempotencyKey.of("order", String.valueOf(userId), requestId, "create");
        String requestDigest = idempotencyService.digest("userId=" + userId + ",skuId=" + skuId + ",quantity="
                + quantity + ",clientType=" + safeContext.clientType() + ",deviceId=" + safeContext.deviceId()
                + ",channel=" + safeContext.channel());
        return shardRoutingOperations.execute("order_record", userId, () -> IdempotencyExecutor.execute(
                idempotencyService, key, "Order", String.valueOf(userId), requestDigest,
                () -> createIdempotent(requestId, userId, skuId, quantity, safeContext, safeTrustContext),
                ignored -> validateIdempotentCreate(findByRequestId(requestId), userId, skuId, quantity, safeContext),
                order -> idempotencyService.digest("orderId=" + order.orderId() + ",status=" + order.status())));
    }

    private Order createIdempotent(String requestId, long userId, long skuId, int quantity,
            OrderClientContext safeContext, ClientTrustContext safeTrustContext) {
        return shardRoutingOperations.execute("order_record", userId, () -> {
            ownershipGuard.checkWrite("order", userId);
            Order order = orderRepository.findByRequestId(requestId)
                    .map(existing -> validateIdempotentCreate(existing, userId, skuId, quantity, safeContext))
                    .orElseGet(() -> {
                        shardRouteIndex.claimRetainedOwner("order-request", requestId, userId);
                        return orderCreateWorkflow.create(requestId, userId, skuId, quantity, safeContext,
                                safeTrustContext);
                    });
            shardRouteIndex.publishCommittedUnique("order-id", Long.toString(order.orderId()), order.userId(),
                    order.createdAt());
            shardRouteIndex.publishCommittedUnique("order-request", order.requestId(), order.userId(),
                    order.createdAt());
            orderRepository.markRoutePublished(order.orderId());
            return order;
        });
    }

    private Order findByRequestId(String requestId) {
        return orderRepository.findByRequestId(requestId)
                .orElseThrow(() -> new BusinessException(ErrorCode.CONFLICT, "idempotent order result is unavailable"));
    }

    public Order get(long orderId) {
        return shardRouteIndex
                .readById("order-id", orderId,
                        owner -> shardRoutingOperations.executeRead("order_record", owner,
                                () -> orderRepository.findById(orderId)),
                        Order::userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "order not found"));
    }

    public OrderPaymentSnapshot paymentSnapshot(long orderId) {
        return shardRoutingOperations.execute("order_record", orderRouteKey(orderId), () -> {
            Order order = findInCurrentShard(orderId);
            if (order.status() == OrderStatus.CREATED || order.status() == OrderStatus.PENDING_RETRY) {
                requireSettledLegacyCoupon(order);
            }
            return new OrderPaymentSnapshot(orderId, order.userId(), order.payableAmount(), order.currency(),
                    order.status().name());
        });
    }

    public List<CompensationCandidate> dueCompensations(int limit, Instant now) {
        return orderRepository.dueCompensations(now, Math.max(1, Math.min(limit, 1000)));
    }

    public boolean claimCompensation(CompensationCandidate candidate, Instant now) {
        return orderRepository.claimCompensation(candidate, now);
    }

    public List<Order> findByStatus(OrderStatus status, int limit) {
        return orderRepository.findByStatus(status, Math.max(1, Math.min(limit, 1000)));
    }

    public Order pay(long orderId) {
        requireNoAmbientTransaction();
        return shardRoutingOperations.execute("order_record", orderRouteKey(orderId), () -> payInShard(orderId));
    }

    private Order payInShard(long orderId) {
        Order order = findInCurrentShard(orderId);
        ownershipGuard.checkWrite("order", order.userId());
        Order pending = claimPaymentConfirmation(order);
        return pending.status() == OrderStatus.PAID ? pending : payAfterRetry(pending);
    }

    // The caller must establish the shard and check ownership before opening the
    // message transaction.
    public Order deferPaymentConfirmation(long orderId) {
        return claimPaymentConfirmation(findInCurrentShard(orderId));
    }

    private Order claimPaymentConfirmation(Order order) {
        if (order.status() == OrderStatus.PAID) {
            return order;
        }
        requireSettledLegacyCoupon(order);
        if (isPendingConfirmation(order)) {
            return order;
        }
        if (order.status() != OrderStatus.CREATED) {
            throw new BusinessException(ErrorCode.CONFLICT, "order cannot be paid from " + order.status());
        }
        Order pending = persistTransition("defer-payment-confirmation", order,
                order.markPendingRetry("payment confirm pending"), null);
        if (pending.status() != OrderStatus.PAID && !isPendingConfirmation(pending)) {
            throw new BusinessException(ErrorCode.CONFLICT, "order changed before payment confirmation was recorded");
        }
        return pending;
    }

    public Order cancel(long orderId) {
        requireNoAmbientTransaction();
        return shardRoutingOperations.execute("order_record", orderRouteKey(orderId), () -> cancelInShard(orderId));
    }

    private Order cancelInShard(long orderId) {
        Order order = findInCurrentShard(orderId);
        ownershipGuard.checkWrite("order", order.userId());
        if (order.status() == OrderStatus.CANCELLED || order.status() == OrderStatus.CLOSED) {
            return order;
        }
        requireSettledLegacyCoupon(order);
        if (order.status() == OrderStatus.PAID || isPendingConfirmation(order)) {
            throw new BusinessException(ErrorCode.CONFLICT, "paid or confirming order requires refund flow");
        }
        if (isPendingRelease(order)) {
            return cancelAfterRetry(order);
        }
        Order pending = persistTransition("defer-cancellation", order,
                order.markPendingRetry("inventory release pending"), null);
        if (pending.status() == OrderStatus.CANCELLED || pending.status() == OrderStatus.CLOSED) {
            return pending;
        }
        if (!isPendingRelease(pending)) {
            throw new BusinessException(ErrorCode.CONFLICT, "order changed before cancellation was recorded");
        }
        return cancelAfterRetry(pending);
    }

    public Order retryPending(long orderId) {
        requireNoAmbientTransaction();
        return shardRoutingOperations.execute("order_record", orderRouteKey(orderId),
                () -> retryPendingInShard(orderId));
    }

    private Order retryPendingInShard(long orderId) {
        Order order = findInCurrentShard(orderId);
        ownershipGuard.checkWrite("order", order.userId());
        if (order.status() != OrderStatus.PENDING_RETRY) {
            return order;
        }
        requireSettledLegacyCoupon(order);
        if (isPendingConfirmation(order)) {
            return payAfterRetry(order);
        }
        if (isPendingRelease(order)) {
            return cancelAfterRetry(order);
        }
        var request = new ReserveInventoryRequest(order.inventoryReservationId(), order.skuId(), order.quantity());
        InventoryReservation reservation = request.correlate(inventoryClient.reserve(request));
        if (reservation.reserved()) {
            Order created = order.markCreated();
            return persistTransition("retry-reserve", order, created, EventTypes.ORDER_CREATED);
        }
        if (reservation.released()) {
            return persistTransition("reserve-rejected", order, order.markCancelled(), EventTypes.ORDER_CANCELLED);
        }
        Order pending = order.markPendingRetry("inventory reserve pending");
        return persistTransition("retry-pending", order, pending, null);
    }

    private Order validateIdempotentCreate(Order existing, long userId, long skuId, int quantity,
            OrderClientContext clientContext) {
        if (existing.userId() != userId || existing.skuId() != skuId || existing.quantity() != quantity
                || existing.clientType() != clientContext.clientType()
                || !existing.deviceId().equals(clientContext.deviceId())
                || !existing.channel().equals(clientContext.channel())) {
            throw new BusinessException(ErrorCode.CONFLICT, "requestId already used by different order request");
        }
        return existing;
    }

    private ClientTrustContext normalizeTrustContext(ClientTrustContext trustContext, long userId,
            OrderClientContext clientContext) {
        ClientTrustContext base = trustContext == null ? ClientTrustContext.anonymous() : trustContext;
        return base.withDefaults(userId, clientContext.deviceId(), clientContext.channel());
    }

    private Order payAfterRetry(Order order) {
        InventoryReservation reservation =
                inventoryClient.confirm(order.inventoryReservationId(), order.skuId(), order.quantity());
        if (!matchesOrder(order, reservation)) {
            return order;
        }
        if (reservation.released()) {
            Order releasing = persistTransition("cancel-unfulfillable-payment", order,
                    order.markPendingRetry("inventory release pending"), null);
            return isPendingRelease(releasing) ? cancelAfterRetry(releasing) : releasing;
        }
        if (reservation.confirmed()) {
            Order paid = order.markPaid();
            Order persisted = persistTransition("retry-pay", order, paid, EventTypes.ORDER_PAID);
            if (persisted.equals(paid)) {
                businessMetrics.increment(BusinessMetricNames.ORDER_PAID, "channel", order.channel());
            }
            return persisted;
        }
        return order;
    }

    private Order cancelAfterRetry(Order order) {
        InventoryReservation reservation =
                inventoryClient.cancelReservation(order.inventoryReservationId(), order.skuId(), order.quantity());
        if (matchesOrder(order, reservation) && reservation.released()) {
            Order cancelled = order.markCancelled();
            Order persisted = persistTransition("retry-cancel", order, cancelled, EventTypes.ORDER_CANCELLED);
            if (persisted.equals(cancelled)) {
                businessMetrics.increment(BusinessMetricNames.ORDER_CANCELLED, "channel", order.channel());
            }
            return persisted;
        }
        return order;
    }

    private boolean matchesOrder(Order order, InventoryReservation reservation) {
        return reservation != null
                && reservation.matches(order.inventoryReservationId(), order.skuId(), order.quantity());
    }

    private Order persistTransition(String operation, Order current, Order next, String eventType) {
        return localTransaction.execute(operation, () -> {
            if (!orderRepository.updateStatus(current, next)) {
                return findInCurrentShard(current.orderId());
            }
            if (eventType != null) {
                appendEvent(next, eventType);
            }
            return next;
        });
    }

    public Order findInCurrentShard(long orderId) {
        return orderRepository.findById(orderId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "order not found"));
    }

    private boolean isPendingConfirmation(Order order) {
        return order.status() == OrderStatus.PENDING_RETRY && ("payment confirm pending".equals(order.failureReason())
                || "coupon confirm pending".equals(order.failureReason()));
    }

    private void requireSettledLegacyCoupon(Order order) {
        if ((order.couponId() != null && !order.couponId().isBlank())
                || "coupon confirm pending".equals(order.failureReason())) {
            throw new BusinessException(ErrorCode.CONFLICT, "legacy coupon requires reconciliation");
        }
    }

    private boolean isPendingRelease(Order order) {
        return order.status() == OrderStatus.PENDING_RETRY && "inventory release pending".equals(order.failureReason());
    }

    private void requireNoAmbientTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("order orchestration must run outside a database transaction");
        }
    }

    private void appendEvent(Order order, String eventType) {
        outboxRepository.save(OutboxEvent.create("order-event-" + idGenerator.nextId(), "Order",
                String.valueOf(order.orderId()), eventType, "order", "0.1.0", orderEventPayload(order)));
    }

    private OrderEventPayload orderEventPayload(Order order) {
        return new OrderEventPayload(order.orderId(), order.userId(), order.skuId(), order.quantity(),
                order.clientType().name(), order.deviceId(), order.channel(), order.unitPrice(), order.subtotalAmount(),
                order.discountAmount(), order.payableAmount(), order.currency(), order.priceVersion(), order.couponId(),
                order.inventoryReservationId(), order.status().name());
    }

    private long orderRouteKey(long orderId) {
        return shardRouteIndex.ownerBeforeMutation("order-id", orderId);
    }

    private static IdempotencyService localIdempotencyService() {
        return new IdempotencyService(new InMemoryIdempotencyRepository(), Clock.systemUTC(), Duration.ofSeconds(30),
                Duration.ofDays(1));
    }
}
