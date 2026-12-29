package com.emall.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.sharding.DefaultShardRoutingOperations;
import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.task.DistributedTaskLock;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.math.BigDecimal;
import java.util.Map;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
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
    void slowReceiptStorageNeverRunsOnTheProducerCompletionThread() throws Exception {
        var storage = mock(OutboxRepository.class);
        var first = orderEvent("slow", "1", 1).withAggregateVersion(1);
        var second = orderEvent("healthy", "2", 2).withAggregateVersion(1);
        var subscribed = new CountDownLatch(1);
        when(storage.claimPublishable(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            String table = ShardContext.resolveTableName("outbox_event");
            if (table.endsWith("_00")) {
                String token = call.getArgument(0);
                var deadline = Instant.now().plusSeconds(30);
                return List.of(first.claimed(token, deadline), second.claimed(token, deadline));
            }
            subscribed.countDown();
            return List.of();
        });
        var writing = new CountDownLatch(1);
        var healthy = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var threads = new CopyOnWriteArrayList<String>();
        when(storage.finishClaim(anyString(), any())).thenAnswer(call -> {
            threads.add(Thread.currentThread().getName());
            if (call.getArgument(1, OutboxEvent.class).eventId().equals("slow")) {
                writing.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            } else {
                healthy.countDown();
            }
            return true;
        });
        var a = new CompletableFuture<SendResult<String, String>>();
        var b = new CompletableFuture<SendResult<String, String>>();
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenReturn(a, b);
        var worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "outbox-test-worker"));
        var producer = Executors.newSingleThreadExecutor(r -> new Thread(r, "producer-test-io"));
        var target = sharded(storage);
        try {
            var batch = worker.submit(() -> target.publishBatch(1000));
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(target.retryFailedNow(10)).isZero();
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).rescheduleFailed(any(), anyInt());
            target.close();
            assertThatThrownBy(() -> target.publishBatch(1)).hasMessage("outbox publisher is closed");
            producer.submit(() -> a.complete(null));
            assertThat(writing.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(producer.submit(() -> b.complete(null)).get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(healthy.await(2, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            assertThat(batch.get(5, TimeUnit.SECONDS)).isEqualTo(2);
            assertThat(threads).hasSize(2).allMatch(name -> name.startsWith("outbox-receipts-order-"));
        } finally {
            release.countDown();
            worker.shutdownNow();
            producer.shutdownNow();
            target.close();
        }
    }

    @Test
    void failureClaimingALaterShardDoesNotDiscardEarlierClaims() throws Exception {
        var storage = mock(OutboxRepository.class);
        var target = sharded(storage);
        var event = orderEvent("kept", "70005", 70005L).withAggregateVersion(1);
        var scanFailed = new java.util.concurrent.CountDownLatch(1);
        when(storage.claimPublishable(anyString(), any(), any(), anyInt()))
                .thenAnswer(call -> switch (ShardContext.resolveTableName("outbox_event")) {
                    case "outbox_event_00" ->
                        List.of(event.claimed(call.getArgument(0), Instant.now().plusSeconds(30)));
                    case "outbox_event_07" -> {
                        scanFailed.countDown();
                        throw new IllegalStateException("unavailable shard");
                    }
                    default -> List.of();
                });
        var finished = new ArrayList<String>();
        when(storage.finishClaim(anyString(), any())).thenAnswer(call -> {
            var outcome = call.getArgument(1, OutboxEvent.class);
            finished.add(ShardContext.resolveTableName("outbox_event") + ":" + outcome.status());
            return true;
        });
        var ack = new CompletableFuture<SendResult<String, String>>();
        when(kafkaTemplate.send(anyString(), anyString(), anyString())).thenReturn(ack);
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var batch = worker.submit(() -> target.publishBatch(16));
            assertThat(scanFailed.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> batch.get(50, java.util.concurrent.TimeUnit.MILLISECONDS))
                    .isInstanceOf(java.util.concurrent.TimeoutException.class);
            ack.complete(null);
            assertThatThrownBy(() -> batch.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasRootCauseMessage("unavailable shard");
            assertThat(finished).containsExactly("outbox_event_00:PUBLISHED");
        } finally {
            ack.complete(null);
            worker.shutdownNow();
        }
    }

    @Test
    void immediateRetryReschedulesAndClaimsFromTheSameBoundedShards() {
        var storage = mock(OutboxRepository.class);
        var target = sharded(storage);
        var resumed = new ArrayList<String>();
        var claimed = new ArrayList<String>();
        when(storage.rescheduleFailed(any(), anyInt())).thenAnswer(call -> {
            resumed.add(ShardContext.resolveTableName("outbox_event"));
            return 0;
        });
        when(storage.claimPublishable(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            claimed.add(ShardContext.resolveTableName("outbox_event"));
            return List.of();
        });
        assertThat(target.retryFailedNow(16)).isZero();
        assertThat(resumed).hasSize(8).doesNotHaveDuplicates();
        assertThat(claimed).containsExactlyElementsOf(resumed);
    }

    private OutboxPublisherSupport sharded(OutboxRepository storage) {
        var properties = new ShardRoutingProperties();
        properties.setEnabled(true);
        properties.setTables(Map.of("outbox_event", new ShardRoutingProperties.TableRule("outbox_event", 16)));
        return new OutboxPublisherSupport(storage, kafkaTemplate,
                new ObjectMapper().registerModule(new JavaTimeModule()), "order", "order-events",
                mock(DistributedTaskLock.class), BusinessMetrics.noop(), new DefaultShardRoutingOperations(properties),
                "outbox_event") {
        };
    }

    @Test
    void immediateRetryDoesNotMultiplyItsRecordBudgetAcrossShards() {
        var storage = mock(OutboxRepository.class);
        var target = sharded(storage);
        var resumed = new java.util.concurrent.atomic.AtomicInteger();
        when(storage.rescheduleFailed(any(), anyInt())).thenAnswer(call -> {
            int count = call.getArgument(1);
            resumed.addAndGet(count);
            return count;
        });
        assertThat(target.retryFailedNow(3)).isZero();
        assertThat(resumed.get()).isEqualTo(3);
        org.mockito.Mockito.verify(storage, org.mockito.Mockito.times(8)).claimPublishable(anyString(), any(), any(),
                anyInt());
    }

    @Test
    void refusesExpiredMissingOrForeignLeasesBeforeSending() {
        var storage = mock(OutboxRepository.class);
        var event = orderEvent("delayed", "70006", 70006L).withAggregateVersion(1);
        when(storage.claimPublishable(anyString(), any(), any(), anyInt())).thenAnswer(call -> {
            String token = call.getArgument(0);
            return List.of(event.claimed(token, Instant.EPOCH), event.claimed(token, null),
                    event.claimed("other", Instant.now().plusSeconds(60)));
        });
        var target = new TestPublisher(storage, kafkaTemplate);
        try {
            assertThat(target.publishBatch(3)).isZero();
            verifyNoInteractions(kafkaTemplate);
            org.mockito.Mockito.verify(storage, org.mockito.Mockito.never()).finishClaim(anyString(), any());
        } finally {
            target.close();
        }
    }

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
