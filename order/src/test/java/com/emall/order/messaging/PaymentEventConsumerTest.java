package com.emall.order.messaging;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.emall.common.event.EventContractException;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.messaging.InMemoryProcessedMessageRepository;
import com.emall.common.messaging.MessageReceiptKey;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.order.payment.OrderPaymentConfirmationService;
import com.emall.common.rpc.OrderPaymentConfirmationCommand;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class PaymentEventConsumerTest {
    private static final BigDecimal PAID_AMOUNT = new BigDecimal("99.00");
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final OrderPaymentConfirmationService orderService = mock(OrderPaymentConfirmationService.class);
    private final InMemoryProcessedMessageRepository receipts = new InMemoryProcessedMessageRepository();
    private final PaymentEventConsumer consumer =
            new PaymentEventConsumer(objectMapper, orderService, BusinessMetrics.noop(), receipts, 2);

    @BeforeEach
    void localOrder() {
        when(orderService.localOrderOwner(90001L)).thenReturn(10001L);
    }

    @Test
    void replayAfterLocalDirectoryLossUsesTheOriginalUserReceipt() throws Exception {
        var key = new MessageReceiptKey("payment-event-90001", 10001L);
        receipts.markProcessing(key);
        receipts.markProcessed(key);

        consumer.onPaymentEvent(message());

        verify(orderService).localOrderOwner(90001L);
        verifyNoMoreInteractions(orderService);
    }

    @Test
    void shouldRecordPaymentIntentOnceForDuplicatedPaymentSuccessEvent() throws Exception {
        String message = message();

        consumer.onPaymentEvent(message);
        consumer.onPaymentEvent(message);

        verify(orderService, times(1))
                .defer(new OrderPaymentConfirmationCommand(90001L, 80001L, PAID_AMOUNT, "CNY", "trade-1"), 10001L);
    }

    @ParameterizedTest
    @CsvSource({"Order,80001,SUCCEEDED", "Payment,80002,SUCCEEDED", "Payment,80001,REFUNDED"})
    void rejectsInconsistentPaymentBeforeAcceptingCorrectedReplay(String type, String id, String status)
            throws Exception {
        var wire = (ObjectNode) objectMapper.readTree(message());
        wire.put("aggregateType", type).put("aggregateId", id);
        ((ObjectNode) wire.required("payload")).put("status", status);
        assertThatThrownBy(() -> consumer.onPaymentEvent(wire.toString())).isInstanceOf(EventContractException.class);
        verifyNoInteractions(orderService);

        consumer.onPaymentEvent(message());
        verify(orderService).defer(new OrderPaymentConfirmationCommand(90001L, 80001L, PAID_AMOUNT, "CNY", "trade-1"),
                10001L);
    }

    @Test
    void legacyPaymentWithoutTradeReferenceStillDefersToTheConfirmationWorker() throws Exception {
        var wire = (ObjectNode) objectMapper.readTree(message());
        wire.remove("producer");
        wire.remove("aggregateVersion");
        ((ObjectNode) wire.required("payload")).remove("channelTradeNo");
        consumer.onPaymentEvent(wire.toString());
        verifyNoInteractions(orderService);
    }

    private String message() throws Exception {
        PaymentEventPayload payload =
                new PaymentEventPayload(80001L, 90001L, 10001L, PAID_AMOUNT, "SUCCEEDED", "CNY", "trade-1");
        OutboxEvent event = OutboxEvent.create("payment-event-90001", "Payment", "80001", EventTypes.PAYMENT_SUCCEEDED,
                "payment", "1.0.0", payload).withAggregateVersion(1);
        return objectMapper.writeValueAsString(event);
    }
}
