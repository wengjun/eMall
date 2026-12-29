package com.emall.order.messaging;

import com.emall.common.event.EventContractException;
import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.messaging.AggregateVersionGuard;
import com.emall.common.messaging.InMemoryAggregateVersionGuard;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.ProcessedMessageRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.order.payment.OrderPaymentConfirmationService;
import com.emall.common.rpc.OrderPaymentConfirmationCommand;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

@Component
public class PaymentEventConsumer {
    private final OrderPaymentConfirmationService confirmations;
    private final MessageConsumerTemplate consumerTemplate;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OwnershipGuard ownershipGuard;

    public PaymentEventConsumer(ObjectMapper objectMapper, OrderPaymentConfirmationService confirmations,
            BusinessMetrics businessMetrics, ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.payment-consumer-max-attempts:4}") int maxAttempts) {
        this(objectMapper, confirmations, businessMetrics, processedMessageRepository, maxAttempts, null,
                ShardRoutingOperations.noop(), ShardRouteIndex.local(), new InMemoryAggregateVersionGuard(),
                OwnershipGuard.noop(), 3);
    }

    @Autowired
    public PaymentEventConsumer(ObjectMapper objectMapper, OrderPaymentConfirmationService confirmations,
            BusinessMetrics businessMetrics, ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.payment-consumer-max-attempts:4}") int maxAttempts,
            PlatformTransactionManager transactionManager, ShardRoutingOperations shardRoutingOperations,
            ShardRouteIndex shardRouteIndex, AggregateVersionGuard aggregateVersionGuard, OwnershipGuard ownershipGuard,
            @Value("${emall.order.local-transaction-timeout-seconds:3}") int transactionTimeoutSeconds) {
        this.confirmations = confirmations;
        this.shardRoutingOperations = shardRoutingOperations;
        this.shardRouteIndex = shardRouteIndex;
        this.ownershipGuard = ownershipGuard;
        this.consumerTemplate = new MessageConsumerTemplate(objectMapper, processedMessageRepository, businessMetrics,
                maxAttempts, "order-payment-consumer", transactionManager, aggregateVersionGuard,
                Math.max(1, Math.min(transactionTimeoutSeconds, 30)));
    }

    @KafkaListener(topics = "${emall.events.payment-topic:emall.payment.events}",
            groupId = "${spring.kafka.consumer.group-id:order}")
    public void onPaymentEvent(String message) throws JsonProcessingException {
        OutboxEvent event = consumerTemplate.decode(message);
        if (!EventTypes.PAYMENT_SUCCEEDED.equals(event.eventType())) {
            return;
        }
        EventContractRegistry.validate(event);
        PaymentEventPayload payload = PaymentEventPayload.from(event);
        // Legacy events lack a trade reference; the payment confirmation worker will
        // deliver the full command.
        if (payload.channelTradeNo() == null) {
            return;
        }
        if (!"Payment".equals(event.aggregateType()) || !Long.toString(payload.paymentId()).equals(event.aggregateId())
                || !"SUCCEEDED".equals(payload.status())) {
            throw new EventContractException("payment success does not match its envelope or status");
        }
        long orderId = payload.orderId();
        long userId = shardRouteIndex.ownerBeforeMutation("order-id", Long.toString(orderId),
                () -> confirmations.localOrderOwner(orderId));
        ownershipGuard.checkWrite("order", userId);
        // Keep routing and ownership lookups outside the local consume transaction.
        var command = new OrderPaymentConfirmationCommand(orderId, payload.paymentId(), payload.amount(),
                payload.currency(), payload.channelTradeNo());
        shardRoutingOperations.execute("order_record", userId, () -> consumerTemplate.consumeOwned(event,
                EventTypes.PAYMENT_SUCCEEDED, userId, ignored -> confirmations.defer(command, payload.userId())));
    }
}
