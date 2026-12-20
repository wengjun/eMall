package com.emall.inventory.messaging;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.messaging.InMemoryProcessedMessageRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.inventory.service.InventoryService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class OrderFailureEventConsumerTest {
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final InventoryService inventoryService = mock(InventoryService.class);
    private final OrderFailureEventConsumer consumer = new OrderFailureEventConsumer(objectMapper, inventoryService,
            BusinessMetrics.noop(), new InMemoryProcessedMessageRepository(), 2);

    @Test
    void shouldReleaseInventoryReservationOnceForDuplicatedOrderCancelledEvent() throws Exception {
        org.mockito.Mockito.when(inventoryService.reservationSku("reservation-001")).thenReturn(30001L);
        String message = message();

        consumer.onOrderEvent(message);
        consumer.onOrderEvent(message);

        verify(inventoryService, times(1)).releaseInCurrentShard("reservation-001", 30001L, 1);
    }

    private String message() throws Exception {
        OrderEventPayload payload =
                new OrderEventPayload(90001L, 10001L, 30001L, 1, "WEB", "device-1", "direct", BigDecimal.TEN,
                        BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, "CNY", 1L, "", "reservation-001", "CANCELLED");
        OutboxEvent event = OutboxEvent
                .create("order-event-90001", "Order", "90001", EventTypes.ORDER_CANCELLED, "order", "1.0.0", payload)
                .withAggregateVersion(1);
        return objectMapper.writeValueAsString(event);
    }

    @Test
    void rejectsAnOrderIdOrStatusThatDoesNotMatchTheCancellation() throws Exception {
        var wire = (com.fasterxml.jackson.databind.node.ObjectNode) objectMapper.readTree(message());
        wire.put("aggregateId", "90002");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> consumer.onOrderEvent(wire.toString()))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        wire.put("aggregateId", "90001");
        ((com.fasterxml.jackson.databind.node.ObjectNode) wire.required("payload")).put("status", "PAID");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> consumer.onOrderEvent(wire.toString()))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        org.mockito.Mockito.verifyNoInteractions(inventoryService);
    }

    @Test
    void rejectsMismatchedEventSkuBeforeRecordingTheMessage() throws Exception {
        org.mockito.Mockito.when(inventoryService.reservationSku("reservation-001")).thenReturn(7L, 30001L);
        var event = message();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> consumer.onOrderEvent(event))
                .isInstanceOf(com.emall.common.exception.BusinessException.class).hasMessageContaining("SKU");
        consumer.onOrderEvent(event);
        verify(inventoryService).releaseInCurrentShard("reservation-001", 30001L, 1);
    }
}
