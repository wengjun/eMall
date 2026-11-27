package com.emall.order.saga;

import com.emall.order.integration.InventoryClient;
import com.emall.order.repository.OrderRepository;
import com.emall.common.sharding.ShardRoutingOperations;
import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import org.springframework.stereotype.Service;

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

    public OrderCreateSaga start(long sagaId, String requestId, long orderId, long userId, long skuId) {
        return stateService.find(requestId).map(existing -> {
            if (existing.userId() != userId || existing.skuId() != skuId) {
                throw new IllegalStateException("order saga request ID was reused with different arguments");
            }
            if (requiresLegacyReconciliation(existing)) {
                throw new IllegalStateException("legacy coupon saga requires reconciliation");
            }
            if (existing.status() == OrderSagaStatus.COMPENSATED) {
                return stateService.save(existing.restart(Instant.now()));
            }
            if (existing.status() != OrderSagaStatus.RUNNING) {
                throw new IllegalStateException("order saga is not restartable from " + existing.status());
            }
            return existing;
        }).orElseGet(() -> stateService
                .save(OrderCreateSaga.start(sagaId, requestId, orderId, userId, skuId, Instant.now())));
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
        shardRoutingOperations.execute("order_create_saga", saga.userId(), () -> {
            compensateInShard(saga, error);
            return null;
        });
    }

    public void recover(OrderCreateSaga saga) {
        shardRoutingOperations.execute("order_create_saga", saga.userId(), () -> {
            OrderCreateSaga current = stateService.require(saga.requestId());
            if (!sameVersion(current, saga)) {
                return null;
            }
            if (current.stage() == OrderSagaStage.ORDER_PERSISTED && ownsPersistedOrder(current)) {
                stateService.save(current.status(OrderSagaStatus.COMPLETED, null, null));
            } else {
                compensateInShard(current, "stale order creation saga");
            }
            return null;
        });
    }

    private void compensateInShard(OrderCreateSaga expected, String error) {
        String requestId = expected.requestId();
        OrderCreateSaga current = stateService.require(requestId);
        if (!sameVersion(current, expected)) {
            return;
        }
        if (current.status() == OrderSagaStatus.COMPLETED || current.status() == OrderSagaStatus.COMPENSATED) {
            return;
        }
        if (ownsPersistedOrder(current)) {
            stateService.save(current.status(OrderSagaStatus.COMPLETED, null, null));
            return;
        }
        if (requiresLegacyReconciliation(current)) {
            stateService
                    .save(current.status(OrderSagaStatus.MANUAL_REVIEW, "legacy coupon requires reconciliation", null));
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

    private boolean ownsPersistedOrder(OrderCreateSaga saga) {
        return orderRepository.findById(saga.orderId())
                .filter(order -> order.userId() == saga.userId() && saga.requestId().equals(order.requestId()))
                .isPresent();
    }

    private boolean releaseInventory(OrderCreateSaga saga) {
        if (saga.stage().ordinal() < OrderSagaStage.INVENTORY_RESERVING.ordinal()
                || saga.stage() == OrderSagaStage.RESOURCES_RELEASED) {
            return true;
        }
        try {
            InventoryClient.InventoryReservation reservation =
                    inventoryClient.cancelReservation(saga.inventoryReservationId(), saga.skuId());
            return reservation != null && reservation.released() && reservation.skuId() == saga.skuId()
                    && Objects.equals(reservation.requestId(), saga.inventoryReservationId());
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
