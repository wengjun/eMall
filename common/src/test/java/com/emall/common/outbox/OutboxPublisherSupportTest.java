package com.emall.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import com.emall.common.task.DistributedTaskLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.math.BigDecimal;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;

class OutboxPublisherSupportTest {
    private final KafkaTemplate<String, String> kafkaTemplate = mock(KafkaTemplate.class);
    private final TestOutboxRepository repository = new TestOutboxRepository();
    private final TestPublisher publisher = new TestPublisher(repository, kafkaTemplate);

    @Test
    void shouldMarkEventPublishedAfterKafkaSuccess() {
        @SuppressWarnings("unchecked")
        SendResult<String, String> sendResult = mock(SendResult.class);
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.completedFuture(sendResult));
        OutboxEvent event = orderEvent("event-001", "70001", 70001L);
        repository.save(event);

        int published = publisher.publishBatch(10);

        assertThat(published).isOne();
        assertThat(repository.saved("event-001").status()).isEqualTo(OutboxStatus.PUBLISHED);
        assertThat(repository.saved("event-001").publishedAt()).isNotNull();
    }

    @Test
    void shouldMarkEventFailedAfterKafkaFailure() {
        when(kafkaTemplate.send(anyString(), anyString(), anyString()))
                .thenReturn(CompletableFuture.failedFuture(new IllegalStateException("kafka unavailable")));
        OutboxEvent event = orderEvent("event-002", "70002", 70002L);
        repository.save(event);

        int published = publisher.publishBatch(10);

        assertThat(published).isZero();
        assertThat(repository.saved("event-002").status()).isEqualTo(OutboxStatus.FAILED);
        assertThat(repository.saved("event-002").retryCount()).isOne();
        assertThat(repository.saved("event-002").lastError()).contains("kafka unavailable");
    }

    @Test
    void shouldDeadLetterInvalidContractBeforeSendingToKafka() {
        OutboxEvent malformed = OutboxEvent.create("event-invalid", "Order", "70003", EventTypes.ORDER_CREATED,
                Map.of("unexpected", true));
        repository.save(malformed);

        assertThat(publisher.publishBatch(10)).isZero();
        assertThat(repository.saved("event-invalid").status()).isEqualTo(OutboxStatus.DEAD);
        assertThat(repository.saved("event-invalid").errorCode()).isEqualTo("CONTRACT_INVALID");
        verifyNoInteractions(kafkaTemplate);
    }

    @Test
    void lateFailureCannotOverwriteNewOwnersAcknowledgment() {
        var event = repository.save(orderEvent("expired", "70004", 70004L));
        var now = Instant.now();
        var first = repository.claimPublishable("first", now, Duration.ofSeconds(1), 1).get(0);
        var second = repository.claimPublishable("second", now.plusSeconds(2), Duration.ofSeconds(1), 1).get(0);
        assertThat(repository.finishClaim("second", second.published())).isTrue();
        assertThat(repository.finishClaim("first", first.failed(now, "TIMEOUT", "late failure"))).isFalse();
        assertThat(repository.saved(event.eventId()).status()).isEqualTo(OutboxStatus.PUBLISHED);
    }

    private OutboxEvent orderEvent(String eventId, String aggregateId, long orderId) {
        OrderEventPayload payload =
                new OrderEventPayload(orderId, 10001L, 30001L, 1, "WEB", "device-1", "direct", BigDecimal.TEN,
                        BigDecimal.TEN, BigDecimal.ZERO, BigDecimal.TEN, "CNY", 1L, "", "reservation-1", "CREATED");
        return OutboxEvent.create(eventId, "Order", aggregateId, EventTypes.ORDER_CREATED, "order", "1.0.0", payload);
    }

    private static final class TestPublisher extends OutboxPublisherSupport {
        private TestPublisher(OutboxRepository repository, KafkaTemplate<String, String> kafkaTemplate) {
            super(repository, kafkaTemplate, new ObjectMapper().registerModule(new JavaTimeModule()), "order",
                    "order-events", mock(DistributedTaskLock.class));
        }
    }

    private static final class TestOutboxRepository extends InMemoryOutboxRepositorySupport {
        private OutboxEvent saved(String eventId) {
            return findEvent(eventId);
        }
    }
}
