package com.emall.order.messaging;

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
import com.emall.order.service.OrderService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

@Component
public class PaymentEventConsumer {
    private final OrderService orderService;
    private final MessageConsumerTemplate consumerTemplate;
    private final ObjectMapper objectMapper;
    private final ShardRoutingOperations shardRoutingOperations;
    private final ShardRouteIndex shardRouteIndex;
    private final OwnershipGuard ownershipGuard;

    public PaymentEventConsumer(ObjectMapper objectMapper, OrderService orderService, BusinessMetrics businessMetrics,
            ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.payment-consumer-max-attempts:4}") int maxAttempts) {
        this(objectMapper, orderService, businessMetrics, processedMessageRepository, maxAttempts, null,
                ShardRoutingOperations.noop(), ShardRouteIndex.local(), new InMemoryAggregateVersionGuard(),
                OwnershipGuard.noop(), 3);
    }

    @Autowired
    public PaymentEventConsumer(ObjectMapper objectMapper, OrderService orderService, BusinessMetrics businessMetrics,
            ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.payment-consumer-max-attempts:4}") int maxAttempts,
            PlatformTransactionManager transactionManager, ShardRoutingOperations shardRoutingOperations,
            ShardRouteIndex shardRouteIndex, AggregateVersionGuard aggregateVersionGuard, OwnershipGuard ownershipGuard,
            @Value("${emall.order.local-transaction-timeout-seconds:3}") int transactionTimeoutSeconds) {
        this.orderService = orderService;
        this.objectMapper = objectMapper;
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
        OutboxEvent event = objectMapper.readValue(message, OutboxEvent.class);
        if (!EventTypes.PAYMENT_SUCCEEDED.equals(event.eventType())) {
            return;
        }
        EventContractRegistry.validate(event);
        long orderId = PaymentEventPayload.from(event).orderId();
        long userId = shardRouteIndex.resolveRequired("order-id", Long.toString(orderId), orderId);
        ownershipGuard.checkWrite("order", userId);
        // Keep routing and ownership lookups outside the local consume transaction.
        shardRoutingOperations.execute("order_record", userId, () -> consumerTemplate.consume(event,
                EventTypes.PAYMENT_SUCCEEDED, ignored -> orderService.deferPaymentConfirmation(orderId)));
    }
}
