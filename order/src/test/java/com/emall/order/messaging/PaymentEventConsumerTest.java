package com.emall.order.messaging;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.messaging.InMemoryProcessedMessageRepository;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.order.payment.OrderPaymentConfirmationService;
import com.emall.common.rpc.OrderPaymentConfirmationCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.api.Test;

class PaymentEventConsumerTest {
    private static final BigDecimal PAID_AMOUNT = new BigDecimal("99.00");
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final OrderPaymentConfirmationService orderService = mock(OrderPaymentConfirmationService.class);
    private final PaymentEventConsumer consumer = new PaymentEventConsumer(objectMapper, orderService,
            BusinessMetrics.noop(), new InMemoryProcessedMessageRepository(), 2);

    @Test
    void shouldRecordPaymentIntentOnceForDuplicatedPaymentSuccessEvent() throws Exception {
        String message = message();

        consumer.onPaymentEvent(message);
        consumer.onPaymentEvent(message);

        verify(orderService, times(1))
                .defer(new OrderPaymentConfirmationCommand(90001L, 80001L, PAID_AMOUNT, "CNY", "trade-1"), 10001L);
    }

    private String message() throws Exception {
        PaymentEventPayload payload =
                new PaymentEventPayload(80001L, 90001L, 10001L, PAID_AMOUNT, "SUCCEEDED", "CNY", "trade-1");
        OutboxEvent event = OutboxEvent.create("payment-event-90001", "Payment", "80001", EventTypes.PAYMENT_SUCCEEDED,
                "payment", "1.0.0", payload).withAggregateVersion(1);
        return objectMapper.writeValueAsString(event);
    }
}
