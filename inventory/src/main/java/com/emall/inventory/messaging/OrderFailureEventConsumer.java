package com.emall.inventory.messaging;

import com.emall.common.event.EventContractRegistry;
import com.emall.common.event.EventContractException;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.messaging.AggregateVersionGuard;
import com.emall.common.messaging.InMemoryAggregateVersionGuard;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.ProcessedMessageRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.inventory.service.InventoryService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

@Component
public class OrderFailureEventConsumer {
    private final InventoryService inventoryService;
    private final MessageConsumerTemplate consumerTemplate;
    private final ShardRoutingOperations shardRoutingOperations;
    private final OwnershipGuard ownership;

    public OrderFailureEventConsumer(ObjectMapper objectMapper, InventoryService inventoryService,
            BusinessMetrics businessMetrics, ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.order-failure-consumer-max-attempts:4}") int maxAttempts) {
        this(objectMapper, inventoryService, businessMetrics, processedMessageRepository, maxAttempts, null,
                ShardRoutingOperations.noop(), OwnershipGuard.noop(), new InMemoryAggregateVersionGuard());
    }

    @Autowired
    public OrderFailureEventConsumer(ObjectMapper objectMapper, InventoryService inventoryService,
            BusinessMetrics businessMetrics, ProcessedMessageRepository processedMessageRepository,
            @Value("${emall.events.order-failure-consumer-max-attempts:4}") int maxAttempts,
            PlatformTransactionManager transactionManager, ShardRoutingOperations shardRoutingOperations,
            OwnershipGuard ownership, AggregateVersionGuard aggregateVersionGuard) {
        this.inventoryService = inventoryService;
        this.shardRoutingOperations = shardRoutingOperations;
        this.ownership = ownership;
        this.consumerTemplate = new MessageConsumerTemplate(objectMapper, processedMessageRepository, businessMetrics,
                maxAttempts, "inventory-order-failure-consumer", transactionManager, aggregateVersionGuard);
    }

    @KafkaListener(topics = "${emall.events.order-topic:emall.order.events}",
            groupId = "${spring.kafka.consumer.group-id:inventory}")
    public void onOrderEvent(String message) throws JsonProcessingException {
        OutboxEvent event = consumerTemplate.decode(message);
        if (!EventTypes.ORDER_CANCELLED.equals(event.eventType())) {
            consumerTemplate.consume(event, EventTypes.ORDER_CANCELLED, ignored -> {
            });
            return;
        }
        EventContractRegistry.validate(event);
        var payload = OrderEventPayload.from(event);
        if (!"Order".equals(event.aggregateType()) || !Long.toString(payload.orderId()).equals(event.aggregateId())
                || (!event.legacyContract() || event.payload().containsKey("status"))
                        && !"CANCELLED".equals(payload.status())) {
            throw new EventContractException("order cancellation does not match its envelope or status");
        }
        String reservationId = payload.inventoryReservationId();
        if (reservationId.isBlank()) {
            consumerTemplate.consume(event, EventTypes.ORDER_CANCELLED, ignored -> {
            });
            return;
        }
        long skuId = inventoryService.reservationSku(reservationId);
        if ((!event.legacyContract() || event.payload().containsKey("skuId")) && payload.skuId() != skuId) {
            throw new com.emall.common.exception.BusinessException(com.emall.common.api.ErrorCode.CONFLICT,
                    "order cancellation SKU does not match reservation route");
        }
        Integer quantity =
                event.legacyContract() && !event.payload().containsKey("quantity") ? null : payload.quantity();
        shardRoutingOperations.execute("processed_message", skuId, () -> {
            ownership.checkWrite("inventory", skuId);
            return consumerTemplate.consume(event, EventTypes.ORDER_CANCELLED,
                    ignored -> inventoryService.releaseInCurrentShard(reservationId, skuId, quantity));
        });
    }
}
