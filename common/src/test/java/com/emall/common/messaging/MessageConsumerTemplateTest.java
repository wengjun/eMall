package com.emall.common.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import com.emall.common.metrics.BusinessMetrics;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

class MessageConsumerTemplateTest {
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final InMemoryProcessedMessageRepository repository = new InMemoryProcessedMessageRepository();
    private final MessageConsumerTemplate template =
            new MessageConsumerTemplate(objectMapper, repository, BusinessMetrics.noop(), 2, "test-consumer");

    @Test
    void decodesFractionalPayloadNumbersExactlyWithoutChangingTheSharedMapper() throws Exception {
        var amount = new BigDecimal("90071992547409.91");
        var body = new PaymentEventPayload(8L, 7L, 1L, amount, "SUCCEEDED");
        String wire = objectMapper.writeValueAsString(
                OutboxEvent.create("exact-payment", "Payment", "8", EventTypes.PAYMENT_SUCCEEDED, "payment", "1", body)
                        .withAggregateVersion(1));
        assertThat(template.consume(wire, EventTypes.PAYMENT_SUCCEEDED, event -> {
            assertThat(event.payload().get("amount")).isInstanceOf(BigDecimal.class);
            assertThat(PaymentEventPayload.from(event).amount()).isEqualByComparingTo(amount);
        })).isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(objectMapper.isEnabled(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)).isFalse();
    }

    @Test
    void shouldProcessFirstDeliveryAndSkipDuplicateDelivery() throws Exception {
        String message = message(EventTypes.ORDER_PAID);
        AtomicInteger handled = new AtomicInteger();

        ConsumerExecutionResult first =
                template.consume(message, EventTypes.ORDER_PAID, event -> handled.incrementAndGet());
        ConsumerExecutionResult duplicate =
                template.consume(message, EventTypes.ORDER_PAID, event -> handled.incrementAndGet());

        assertThat(first).isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(duplicate).isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThat(handled).hasValue(1);
    }

    @Test
    void lateFailureDoesNotReopenAProcessedMessage() {
        var message = event("processed", 1);
        var calls = new AtomicInteger();
        assertThat(template.consume(message, EventTypes.ORDER_PAID, ignored -> calls.incrementAndGet()))
                .isEqualTo(ConsumerExecutionResult.PROCESSED);

        assertThat(repository.markFailed(message.eventId(), "late", "older attempt")).isZero();
        repository.markDead(message.eventId(), "late", "older attempt");
        assertThat(template.consume(message, EventTypes.ORDER_PAID, ignored -> calls.incrementAndGet()))
                .isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void lateCompletionCannotReplaceADeadReceipt() {
        assertThat(repository.markProcessing("dead")).isTrue();
        assertThat(repository.markFailed("dead", "failed", "first attempt")).isOne();
        repository.markDead("dead", "failed", "first attempt");

        assertThatThrownBy(() -> repository.markProcessed("dead")).isInstanceOf(IllegalStateException.class);
        assertThat(repository.markFailed("dead", "late", "older attempt")).isOne();
        assertThatThrownBy(() -> repository.markProcessing("dead")).isInstanceOf(DeadMessageException.class);
    }

    @Test
    void shouldIgnoreUnexpectedEventTypeWithoutClaimingMessage() throws Exception {
        AtomicInteger handled = new AtomicInteger();

        ConsumerExecutionResult result = template.consume(message(EventTypes.ORDER_CREATED), EventTypes.ORDER_PAID,
                event -> handled.incrementAndGet());

        assertThat(result).isEqualTo(ConsumerExecutionResult.IGNORED);
        assertThat(handled).hasValue(0);
    }

    @Test
    void shouldRetryFailedMessageAndStopAfterDeadLetterThreshold() throws Exception {
        String message = message(EventTypes.ORDER_PAID);

        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, event -> {
            throw new IllegalStateException("downstream unavailable");
        })).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, event -> {
            throw new IllegalStateException("downstream unavailable");
        })).isInstanceOf(DeadMessageException.class);

        assertThatThrownBy(() -> template.consume(message, EventTypes.ORDER_PAID, event -> {
            throw new AssertionError("the terminal handler must not run again");
        })).isInstanceOf(DeadMessageException.class);
    }

    @Test
    void ownerConflictsCannotConsumeOrPoisonTheCorrectDelivery() {
        var handled = new ArrayList<String>();
        java.util.function.Consumer<OutboxEvent> handler = e -> handled.add(e.eventId());
        String type = EventTypes.ORDER_PAID;
        var first = event("first", 5);
        var next = event("next", 6);
        assertThatThrownBy(() -> template.consumeOwned(first, type, 0, handler))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        template.consumeOwned(first, type, 11, handler);
        assertThatThrownBy(() -> template.consumeOwned(first, type, 10, handler))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThatThrownBy(() -> template.consume(first, type, handler))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThatThrownBy(() -> template.consumeOwned(next, type, 10, handler))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThat(template.consumeOwned(next, type, 11, handler)).isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(template.consumeOwned(first, type, 11, handler)).isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThat(handled).containsExactly("first", "next");
    }

    @Test
    void foreignRetriesCannotReopenFailedOrDeadReceipts() {
        var correct = new MessageReceiptKey("retry", 11L);
        var foreign = new MessageReceiptKey("retry", 10L);
        assertThat(repository.markFailed(correct, "initial", "failed")).isOne();
        assertThatThrownBy(() -> repository.markProcessing(foreign))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThatThrownBy(() -> repository.markFailed(foreign, "foreign", "failed"))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThat(repository.markProcessing(correct)).isTrue();
        assertThat(repository.markFailed(correct, "again", "failed")).isEqualTo(2);
        repository.markDead(correct, "dead", "failed");
        assertThatThrownBy(() -> repository.markProcessing(foreign))
                .isInstanceOf(MessageReceiptKey.OwnerConflict.class);
        assertThatThrownBy(() -> repository.markProcessing(correct)).isInstanceOf(DeadMessageException.class);
    }

    @Test
    void shouldIgnoreStaleAggregateVersionWithoutInvokingHandler() {
        AtomicInteger handled = new AtomicInteger();
        OutboxEvent newest = event("event-1002", 2);
        OutboxEvent stale = event("event-1001", 1);

        ConsumerExecutionResult newestResult =
                template.consume(newest, EventTypes.ORDER_PAID, event -> handled.incrementAndGet());
        ConsumerExecutionResult staleResult =
                template.consume(stale, EventTypes.ORDER_PAID, event -> handled.incrementAndGet());

        assertThat(newestResult).isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(staleResult).isEqualTo(ConsumerExecutionResult.STALE);
        assertThat(handled).hasValue(1);
    }

    @Test
    void unsequencedReplayCannotRunAfterTheFirstVersionedDelivery() {
        var handled = new ArrayList<String>();
        java.util.function.Consumer<OutboxEvent> handler = e -> handled.add(e.eventId());
        var fields = event("unused", 1).payload();
        var early = OutboxEvent.create("old-1", "Order", "1001", EventTypes.ORDER_PAID, fields);
        var late = OutboxEvent.create("old-2", "Order", "1001", EventTypes.ORDER_PAID, fields);
        assertThat(template.consume(early, EventTypes.ORDER_PAID, handler))
                .isEqualTo(ConsumerExecutionResult.PROCESSED);
        template.consume(event("modern", 8), EventTypes.ORDER_PAID, handler);
        assertThat(template.consume(early, EventTypes.ORDER_PAID, handler))
                .isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThatThrownBy(() -> template.consume(late, EventTypes.ORDER_PAID, handler))
                .isInstanceOf(com.emall.common.event.EventContractException.class);
        assertThat(handled).containsExactly("old-1", "modern");
    }

    @Test
    void shouldRetryAnEventWhenAggregateVersionHasGap() {
        AtomicInteger handled = new AtomicInteger();
        template.consume(event("event-1001", 1), EventTypes.ORDER_PAID, event -> handled.incrementAndGet());

        assertThatThrownBy(() -> template.consume(event("event-1003", 3), EventTypes.ORDER_PAID,
                event -> handled.incrementAndGet())).isInstanceOf(EventVersionGapException.class)
                .hasMessageContaining("current=1, requested=3");
        assertThat(handled).hasValue(1);
    }

    @Test
    void shouldRejectMalformedContractBeforeInvokingHandler() {
        Instant now = Instant.parse("2026-07-15T00:00:00Z");
        OutboxEvent malformed = new OutboxEvent("event-invalid", "Order", "1001", EventTypes.ORDER_PAID, 1, 1, "order",
                "1.0.0", now, null, null, Map.of("unexpected", true), com.emall.common.event.OutboxStatus.NEW, 0, now,
                now, now, 1, null, null, null, null, null);
        AtomicInteger handled = new AtomicInteger();

        assertThatThrownBy(() -> template.consume(malformed, EventTypes.ORDER_PAID, event -> handled.incrementAndGet()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("orderId");
        assertThat(handled).hasValue(0);
    }

    @Test
    void shouldApplyTimeoutToBusinessAndFailureTransactions() {
        PlatformTransactionManager manager = mock(PlatformTransactionManager.class);
        List<Integer> timeouts = new ArrayList<>();
        when(manager.getTransaction(any(TransactionDefinition.class))).thenAnswer(call -> {
            TransactionDefinition definition = call.getArgument(0);
            assertThat(definition.getPropagationBehavior()).isEqualTo(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            timeouts.add(definition.getTimeout());
            return new SimpleTransactionStatus();
        });
        MessageConsumerTemplate bounded = new MessageConsumerTemplate(objectMapper, repository, BusinessMetrics.noop(),
                4, "bounded", manager, new InMemoryAggregateVersionGuard(), 3);

        assertThatThrownBy(() -> bounded.consume(event("bounded-event", 1), EventTypes.ORDER_PAID, event -> {
            throw new IllegalStateException("local persistence failed");
        })).hasMessageContaining("local persistence failed");

        assertThat(timeouts).containsExactly(3, 3);
    }

    private String message(String eventType) throws Exception {
        OutboxEvent event = event("event-1001", 1, eventType);
        return objectMapper.writeValueAsString(event);
    }

    private OutboxEvent event(String eventId, long aggregateVersion) {
        return event(eventId, aggregateVersion, EventTypes.ORDER_PAID);
    }

    private OutboxEvent event(String eventId, long aggregateVersion, String eventType) {
        OrderEventPayload payload =
                new OrderEventPayload(1001L, 2001L, 3001L, 1, "WEB", "device-1", "direct", BigDecimal.TEN,
                        BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, "CNY", 1L, "", "reservation-1", "PAID");
        return OutboxEvent.create(eventId, "Order", "1001", eventType, "order", "1.0.0", payload)
                .withAggregateVersion(aggregateVersion);
    }
}
