package com.emall.order.repository;

import com.emall.order.domain.Order;
import com.emall.order.domain.OrderStatus;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
public class InMemoryOrderRepository implements OrderRepository {
    private final ConcurrentMap<Long, Order> byId = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, RetrySlot> retries = new ConcurrentHashMap<>();

    private record RetrySlot(int attempts, java.time.Instant due) {
    }
    private final ConcurrentMap<String, Long> idByRequest = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Long> userIdByOrderId = new ConcurrentHashMap<>();

    @Override
    public synchronized Order save(Order order) {
        if (byId.containsKey(order.orderId()) || idByRequest.containsKey(order.requestId())) {
            throw new org.springframework.dao.DuplicateKeyException("order ID or request ID already exists");
        }
        byId.put(order.orderId(), order);
        idByRequest.put(order.requestId(), order.orderId());
        userIdByOrderId.put(order.orderId(), order.userId());
        return order;
    }

    @Override
    public void saveRoute(long orderId, String requestId, long userId) {
        idByRequest.putIfAbsent(requestId, orderId);
        userIdByOrderId.putIfAbsent(orderId, userId);
    }

    @Override
    public void markRoutePublished(long orderId) {
        // Memory mode has no durable projection queue.
    }

    @Override
    public Optional<Order> findById(long orderId) {
        return Optional.ofNullable(byId.get(orderId));
    }

    @Override
    public Optional<Order> findByRequestId(String requestId) {
        Long orderId = idByRequest.get(requestId);
        return orderId == null ? Optional.empty() : findById(orderId);
    }

    @Override
    public Optional<Long> findRouteUserIdByOrderId(long orderId) {
        return Optional.ofNullable(userIdByOrderId.get(orderId));
    }

    @Override
    public Optional<Long> findRouteUserIdByRequestId(String requestId) {
        Long orderId = idByRequest.get(requestId);
        return orderId == null ? Optional.empty() : findRouteUserIdByOrderId(orderId);
    }

    @Override
    public synchronized boolean updateStatus(Order expected, Order order) {
        AtomicFlag updated = new AtomicFlag();
        byId.computeIfPresent(expected.orderId(), (id, existing) -> {
            if (existing.status() != expected.status()
                    || !Objects.equals(existing.failureReason(), expected.failureReason())) {
                return existing;
            }
            updated.mark();
            if (existing.status() != order.status()) {
                retries.remove(order.orderId());
            }
            return order;
        });
        return updated.value();
    }

    @Override
    public List<Order> findByStatus(OrderStatus status, int limit) {
        return byId.values().stream().filter(order -> order.status() == status)
                .sorted(Comparator.comparing(Order::updatedAt)).limit(limit).toList();
    }

    private RetrySlot slot(Order order) {
        return retries.getOrDefault(order.orderId(), new RetrySlot(0, order.updatedAt()));
    }

    @Override
    public synchronized List<CompensationCandidate> dueCompensations(java.time.Instant now, int limit) {
        return byId.values().stream().filter(order -> order.status() == OrderStatus.PENDING_RETRY)
                .filter(order -> !slot(order).due().isAfter(now))
                .sorted(Comparator.comparing(order -> slot(order).due())).limit(limit)
                .map(order -> new CompensationCandidate(order.orderId(), slot(order).attempts())).toList();
    }

    @Override
    public synchronized boolean claimCompensation(CompensationCandidate candidate, java.time.Instant now) {
        Order order = byId.get(candidate.orderId());
        if (order == null || order.status() != OrderStatus.PENDING_RETRY
                || slot(order).attempts() != candidate.attempts() || slot(order).due().isAfter(now)) {
            return false;
        }
        retries.put(order.orderId(), new RetrySlot(candidate.attempts() + 1, now.plus(candidate.delay())));
        return true;
    }

    private static final class AtomicFlag {
        private boolean value;

        void mark() {
            value = true;
        }

        boolean value() {
            return value;
        }
    }
}
