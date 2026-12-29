package com.emall.order.payment;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.rpc.OrderPaymentConfirmationCommand;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderStatus;
import com.emall.order.service.OrderService;
import com.emall.order.transaction.OrderLocalTransaction;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Service
public class OrderPaymentConfirmationService {
    private final OrderService orderService;
    private final OrderPaymentConfirmationRepository repository;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OrderLocalTransaction localTransaction;
    private final OwnershipGuard ownershipGuard;

    public OrderPaymentConfirmationService(OrderService orderService, OrderPaymentConfirmationRepository repository,
            ShardRoutingOperations shardRoutingOperations, ShardRouteIndex shardRouteIndex) {
        this(orderService, repository, shardRoutingOperations, shardRouteIndex, OrderLocalTransaction.direct(),
                OwnershipGuard.noop());
    }

    @Autowired
    public OrderPaymentConfirmationService(OrderService orderService, OrderPaymentConfirmationRepository repository,
            ShardRoutingOperations shardRoutingOperations, ShardRouteIndex shardRouteIndex,
            OrderLocalTransaction localTransaction, OwnershipGuard ownershipGuard) {
        this.orderService = orderService;
        this.repository = repository;
        this.shardRoutingOperations = shardRoutingOperations;
        this.shardRouteIndex = shardRouteIndex;
        this.localTransaction = localTransaction;
        this.ownershipGuard = ownershipGuard;
    }

    public boolean confirm(OrderPaymentConfirmationCommand command) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("payment confirmation must run outside a database transaction");
        }
        validate(command);
        long routeKey = shardRouteIndex.ownerBeforeMutation("order-id", command.orderId());
        return shardRoutingOperations.execute("order_record", routeKey, () -> confirmInShard(command));
    }

    private boolean confirmInShard(OrderPaymentConfirmationCommand command) {
        Order order = orderService.findInCurrentShard(command.orderId());
        if (order.payableAmount().compareTo(command.paidAmount()) != 0
                || !order.currency().equals(command.currency())) {
            return false;
        }
        if (order.status() != OrderStatus.CREATED && order.status() != OrderStatus.PENDING_RETRY
                && order.status() != OrderStatus.PAID) {
            return false;
        }
        ownershipGuard.checkWrite("order", order.userId());
        // Bind and claim the payment direction together. Never wait for inventory in
        // this transaction.
        Order claimed = localTransaction.execute("payment-confirmation", () -> {
            bind(command);
            return orderService.deferPaymentConfirmation(command.orderId());
        });
        return claimed.status() == OrderStatus.PAID || orderService.pay(command.orderId()).status() == OrderStatus.PAID;
    }

    // Only a single database can resolve the receipt owner after losing the
    // in-memory directory.
    public long localOrderOwner(long orderId) {
        return orderService.findInCurrentShard(orderId).userId();
    }

    // The consumer establishes the shard and a local transaction before calling
    // this method.
    public void defer(OrderPaymentConfirmationCommand command, long userId) {
        validate(command);
        Order order = orderService.findInCurrentShard(command.orderId());
        if (order.userId() != userId || order.payableAmount().compareTo(command.paidAmount()) != 0
                || !order.currency().equals(command.currency())) {
            throw new BusinessException(ErrorCode.CONFLICT, "payment event does not match order");
        }
        bind(command);
        orderService.deferPaymentConfirmation(command.orderId());
    }

    private void bind(OrderPaymentConfirmationCommand command) {
        OrderPaymentConfirmation supplied = new OrderPaymentConfirmation(command.orderId(), command.paymentId(),
                command.paidAmount(), command.currency(), command.channelTradeNo(), Instant.now());
        OrderPaymentConfirmation persisted = repository.saveIfAbsent(supplied);
        if (!persisted.matches(command)) {
            throw new BusinessException(ErrorCode.CONFLICT, "order is already bound to another payment");
        }
    }

    private void validate(OrderPaymentConfirmationCommand command) {
        if (command == null || command.orderId() <= 0 || command.paymentId() <= 0 || command.paidAmount() == null
                || command.paidAmount().signum() <= 0 || command.currency() == null || command.currency().isBlank()
                || command.channelTradeNo() == null || command.channelTradeNo().isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "payment confirmation is incomplete");
        }
    }
}
