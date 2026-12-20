package com.emall.order.saga;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.order.domain.Order;
import com.emall.order.integration.InventoryClient;
import com.emall.order.repository.OrderRepository;
import com.emall.common.sharding.ShardRoutingOperations;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class OrderSagaCoordinator {
    private static final int MAXIMUM_COMPENSATION_ATTEMPTS = 12;
    private final OrderSagaStateService stateService;
    private final OrderRepository orderRepository;
    private final InventoryClient inventoryClient;
    private final ShardRoutingOperations shardRoutingOperations;

    public OrderSagaCoordinator(OrderSagaStateService stateService, OrderRepository orderRepository,
            InventoryClient inventoryClient, ShardRoutingOperations shardRoutingOperations) {
        this.stateService = stateService;
        this.orderRepository = orderRepository;
        this.inventoryClient = inventoryClient;
        this.shardRoutingOperations = shardRoutingOperations;
    }

    public static OrderSagaCoordinator local(OrderRepository orderRepository, InventoryClient inventoryClient) {
        return new OrderSagaCoordinator(new OrderSagaStateService(new InMemoryOrderSagaRepository()), orderRepository,
                inventoryClient, ShardRoutingOperations.noop());
    }

    public OrderCreateSaga start(long sagaId, String requestId, long orderId, long userId, long skuId, int quantity) {
        // A losing insert returns the winner. Validate both paths before calling
        // inventory.
        OrderCreateSaga existing = stateService.find(requestId).orElseGet(() -> stateService
                .save(OrderCreateSaga.start(sagaId, requestId, orderId, userId, skuId, quantity, Instant.now())));
        if (!requestId.equals(existing.requestId()) || existing.userId() != userId || existing.skuId() != skuId
                || !Objects.equals(existing.quantity(), quantity)) {
            throw new BusinessException(ErrorCode.CONFLICT, "order saga request arguments do not match");
        }
        if (requiresLegacyReconciliation(existing)) {
            throw new IllegalStateException("legacy coupon saga requires reconciliation");
        }
        if (existing.status() == OrderSagaStatus.COMPENSATED) {
            return stateService.save(existing.restart(Instant.now()));
        }
        if (existing.status() != OrderSagaStatus.RUNNING) {
            throw new BusinessException(ErrorCode.CONFLICT, "order saga is not restartable from " + existing.status());
        }
        return existing;
    }

    public OrderCreateSaga advance(OrderCreateSaga saga, OrderSagaStage stage, String couponId,
            String inventoryReservationId) {
        OrderCreateSaga current = stateService.require(saga.requestId());
        if (current.status() != OrderSagaStatus.RUNNING || !sameVersion(current, saga)) {
            throw new OrderSagaConcurrencyException(saga.requestId(), saga.version());
        }
        if (current.stage().ordinal() >= stage.ordinal()) {
            if (stage == OrderSagaStage.ORDER_PERSISTED) {
                throw new OrderSagaConcurrencyException(saga.requestId(), saga.version());
            }
            return current;
        }
        return stateService.save(current.advance(stage, couponId, inventoryReservationId));
    }

    public void completeAfterCommit(OrderCreateSaga saga) {
        shardRoutingOperations.execute("order_create_saga", saga.userId(), () -> {
            OrderCreateSaga current = stateService.require(saga.requestId());
            if (sameVersion(current, saga) && current.stage() == OrderSagaStage.ORDER_PERSISTED
                    && current.status() == OrderSagaStatus.RUNNING) {
                stateService.save(current.status(OrderSagaStatus.COMPLETED, null, null));
            }
            return null;
        });
    }

    public void compensateAfterRollback(OrderCreateSaga saga, String error) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("saga recovery must run outside a database transaction");
        }
        shardRoutingOperations.execute("order_create_saga", saga.userId(), () -> {
            compensateInShard(saga, error);
            return null;
        });
    }

    public void recover(OrderCreateSaga saga) {
        compensateAfterRollback(saga, "stale order creation saga");
    }

    private void compensateInShard(OrderCreateSaga expected, String error) {
        String requestId = expected.requestId();
        OrderCreateSaga current = stateService.require(requestId);
        if (!sameVersion(current, expected)) {
            return;
        }
        if (current.status() == OrderSagaStatus.COMPLETED || current.status() == OrderSagaStatus.COMPENSATED
                || current.status() == OrderSagaStatus.MANUAL_REVIEW && current.nextRetryAt() == null) {
            return;
        }
        // A missing or contradictory commit witness is not permission to cancel.
        var order = orderRepository.findById(current.orderId()).or(() -> orderRepository.findByRequestId(requestId));
        if (order.isPresent() || current.stage() == OrderSagaStage.ORDER_PERSISTED) {
            if (order.filter(row -> matchesOrder(current, row)).isPresent()) {
                stateService.save(current.status(OrderSagaStatus.COMPLETED, null, null));
            } else {
                stateService.save(current.status(OrderSagaStatus.MANUAL_REVIEW,
                        "persisted order is missing or does not match the saga", null));
            }
            return;
        }
        if (requiresLegacyReconciliation(current)) {
            stateService
                    .save(current.status(OrderSagaStatus.MANUAL_REVIEW, "legacy coupon requires reconciliation", null));
            return;
        }
        if (needsRelease(current) && !requestId.equals(current.inventoryReservationId())) {
            stateService.save(current.status(OrderSagaStatus.MANUAL_REVIEW, "reservation ID mismatch", null));
            return;
        }
        if (needsRelease(current) && (current.quantity() == null || current.quantity() <= 0)) {
            stateService.save(current.status(OrderSagaStatus.MANUAL_REVIEW, "missing reservation quantity", null));
            return;
        }
        if (current.attempts() >= MAXIMUM_COMPENSATION_ATTEMPTS) {
            stateService.save(current.status(OrderSagaStatus.MANUAL_REVIEW, truncate(error), null));
            return;
        }
        Instant nextRetryAt = Instant.now().plus(compensationBackoff(current.attempts()));
        OrderCreateSaga compensating =
                stateService.save(current.status(OrderSagaStatus.COMPENSATING, truncate(error), nextRetryAt));
        boolean inventoryReleased = releaseInventory(compensating);
        OrderCreateSaga latest = stateService.require(requestId);
        if (!sameVersion(latest, compensating)) {
            return;
        }
        if (inventoryReleased) {
            stateService.save(latest.status(OrderSagaStatus.COMPENSATED, truncate(error), null));
            return;
        }
        Instant retryAt = latest.attempts() >= MAXIMUM_COMPENSATION_ATTEMPTS
                ? null
                : Instant.now().plus(compensationBackoff(latest.attempts()));
        stateService.save(latest.status(OrderSagaStatus.MANUAL_REVIEW,
                truncate(error + "; inventoryReleased=" + inventoryReleased), retryAt));
    }

    private boolean sameVersion(OrderCreateSaga current, OrderCreateSaga expected) {
        return current.sagaId() == expected.sagaId() && current.version() == expected.version();
    }

    private boolean matchesOrder(OrderCreateSaga saga, Order order) {
        return order.orderId() == saga.orderId() && order.userId() == saga.userId()
                && saga.requestId().equals(order.requestId()) && order.skuId() == saga.skuId()
                && Objects.equals(saga.quantity(), order.quantity())
                && saga.requestId().equals(saga.inventoryReservationId())
                && saga.inventoryReservationId().equals(order.inventoryReservationId());
    }

    private boolean needsRelease(OrderCreateSaga saga) {
        return saga.stage().ordinal() >= OrderSagaStage.INVENTORY_RESERVING.ordinal()
                && saga.stage() != OrderSagaStage.RESOURCES_RELEASED;
    }

    private boolean releaseInventory(OrderCreateSaga saga) {
        if (!needsRelease(saga)) {
            return true;
        }
        try {
            InventoryClient.InventoryReservation reservation =
                    inventoryClient.cancelReservation(saga.inventoryReservationId(), saga.skuId(), saga.quantity());
            return reservation != null && reservation.released()
                    && reservation.matches(saga.inventoryReservationId(), saga.skuId(), saga.quantity());
        } catch (RuntimeException ex) {
            return false;
        }
    }

    private boolean requiresLegacyReconciliation(OrderCreateSaga saga) {
        return (saga.couponId() != null && !saga.couponId().isBlank()) || saga.stage().name().startsWith("COUPON_");
    }

    private Duration compensationBackoff(int attempts) {
        return Duration.ofSeconds(Math.min(300L, 1L << Math.min(attempts + 1, 8)));
    }

    private String truncate(String value) {
        String safe = Objects.toString(value, "unknown saga failure");
        return safe.substring(0, Math.min(500, safe.length()));
    }
}
