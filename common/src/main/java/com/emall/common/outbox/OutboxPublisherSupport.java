package com.emall.common.outbox;

import com.emall.common.event.OutboxEvent;
import com.emall.common.event.EventContractRegistry;
import com.emall.common.metrics.BusinessMetricNames;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.task.DistributedTaskLock;
import com.emall.common.sharding.ShardRoutingOperations;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.ArrayList;
import org.springframework.kafka.support.SendResult;
import org.springframework.kafka.core.KafkaTemplate;

public abstract class OutboxPublisherSupport {
    private final OutboxRepository outboxRepository;
    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final String serviceName;
    private final String topic;
    private final BusinessMetrics businessMetrics;
    private final ShardRoutingOperations shardRoutingOperations;
    private final String scanLogicalTable;
    private final AtomicInteger nextShard = new AtomicInteger();
    private final OutboxReceiptWriters receiptWriters;
    private final Duration claimLeaseTtl = Duration.ofSeconds(30);
    private final int maxRetryAttempts = 12;

    protected OutboxPublisherSupport(OutboxRepository outboxRepository, KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper, String serviceName, String topic, DistributedTaskLock taskLock) {
        this(outboxRepository, kafkaTemplate, objectMapper, serviceName, topic, taskLock, BusinessMetrics.noop());
    }

    protected OutboxPublisherSupport(OutboxRepository outboxRepository, KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper, String serviceName, String topic, DistributedTaskLock taskLock,
            BusinessMetrics businessMetrics) {
        this(outboxRepository, kafkaTemplate, objectMapper, serviceName, topic, taskLock, businessMetrics,
                ShardRoutingOperations.noop(), "outbox_event");
    }

    protected OutboxPublisherSupport(OutboxRepository outboxRepository, KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper, String serviceName, String topic, DistributedTaskLock taskLock,
            BusinessMetrics businessMetrics, ShardRoutingOperations shardRoutingOperations, String scanLogicalTable) {
        this.outboxRepository = outboxRepository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.serviceName = serviceName;
        this.topic = topic;
        this.receiptWriters = new OutboxReceiptWriters(serviceName, 2, 1000);
        this.businessMetrics = businessMetrics;
        this.shardRoutingOperations = shardRoutingOperations;
        this.scanLogicalTable = scanLogicalTable;
    }

    protected void publishScheduledBatch() {
        publishBatch(100);
    }

    public int publishBatch(int limit) {
        return publishAcrossShards(limit, false);
    }

    public int retryFailedNow(int limit) {
        return publishAcrossShards(limit, true);
    }

    private int publishAcrossShards(int requested, boolean retryFailed) {
        int limit = receiptWriters.reserve(Math.max(1, Math.min(requested, 1000)));
        if (limit == 0) {
            businessMetrics.increment("emall.outbox.receipts.busy", "service", serviceName);
            return 0;
        }
        try {
            return publishReserved(limit, retryFailed);
        } finally {
            receiptWriters.release(limit);
        }
    }

    @PreDestroy
    public void close() {
        receiptWriters.close();
    }

    private int publishReserved(int limit, boolean retryFailed) {
        List<String> keys = shardRoutingOperations.writablePhysicalKeys(scanLogicalTable);
        int shardCount = keys.size();
        if (shardCount == 0) {
            return 0;
        }
        int shardsToScan = Math.min(shardCount, 8);
        int perShardLimit = Math.max(1, (int) Math.ceil((double) limit / shardsToScan));
        List<CompletableFuture<Boolean>> sends = new ArrayList<>(limit);
        RuntimeException scanFailure = null;
        try {
            collectSends(limit, retryFailed, keys, shardsToScan, perShardLimit, sends);
            businessMetrics.increment(BusinessMetricNames.OUTBOX_CLAIMED, "service", serviceName, "topic", topic);
            businessMetrics.recordGauge("emall_outbox_claimed_batch_size", sends.size(), "service", serviceName);
        } catch (RuntimeException ex) {
            scanFailure = ex;
        }
        try {
            CompletableFuture.allOf(sends.toArray(CompletableFuture[]::new)).join();
        } catch (CompletionException ex) {
            if (scanFailure == null) {
                throw ex;
            }
            if (scanFailure != ex) {
                scanFailure.addSuppressed(ex);
            }
        }
        if (scanFailure != null) {
            throw scanFailure;
        }
        return (int) sends.stream().filter(future -> Boolean.TRUE.equals(future.join())).count();
    }

    private void collectSends(int limit, boolean retryFailed, List<String> keys, int shardsToScan, int perShardLimit,
            List<CompletableFuture<Boolean>> sends) {
        int rescheduled = 0;
        for (int offset = 0; offset < shardsToScan && sends.size() < limit; offset++) {
            int shardIndex = Math.floorMod(nextShard.getAndIncrement(), keys.size());
            String key = keys.get(shardIndex);
            String token = UUID.randomUUID().toString();
            int claimLimit = Math.min(limit - sends.size(), perShardLimit);
            int retryLimit = retryFailed ? Math.min(limit - rescheduled, perShardLimit) : 0;
            ShardBatch batch = shardRoutingOperations.withWritablePhysicalKey(scanLogicalTable, key, () -> {
                int resumed = retryLimit > 0 ? outboxRepository.rescheduleFailed(Instant.now(), retryLimit) : 0;
                return new ShardBatch(resumed,
                        outboxRepository.claimPublishable(token, Instant.now(), claimLeaseTtl, claimLimit));
            }, ShardBatch.EMPTY);
            if (batch.events().size() > claimLimit) {
                throw new IllegalStateException("outbox repository exceeded the claim limit");
            }
            rescheduled += batch.rescheduled();
            // Dispatch each shard before another claim can block.
            for (var event : batch.events()) {
                try {
                    sends.add(publishOne(new RoutedOutboxEvent(key, token, event)));
                } catch (RuntimeException ex) {
                    sends.add(CompletableFuture.failedFuture(ex));
                }
            }
        }
    }

    private CompletableFuture<Boolean> publishOne(RoutedOutboxEvent routedEvent) {
        OutboxEvent event = routedEvent.event();
        try {
            EventContractRegistry.validate(event);
        } catch (IllegalArgumentException ex) {
            finish(routedEvent, event.dead("CONTRACT_INVALID", ex.getMessage()));
            return CompletableFuture.completedFuture(false);
        }
        try {
            String message = serialize(event);
            if (event.status() != com.emall.common.event.OutboxStatus.PROCESSING
                    || !routedEvent.token().equals(event.claimedBy()) || event.claimedUntil() == null
                    || !Instant.now().isBefore(event.claimedUntil())) {
                businessMetrics.increment("emall.outbox.claim.lost", "service", serviceName, "topic", topic);
                return CompletableFuture.completedFuture(false);
            }
            CompletableFuture<SendResult<String, String>> send =
                    kafkaTemplate.send(topic, event.aggregateId(), message);
            return send.handleAsync((result, error) -> {
                boolean won = finish(routedEvent, error == null ? event.published() : failedEvent(event, error));
                return won && error == null;
            }, receiptWriters);
        } catch (JsonProcessingException | RuntimeException ex) {
            finish(routedEvent, failedEvent(event, ex));
            return CompletableFuture.completedFuture(false);
        }
    }

    private OutboxEvent failedEvent(OutboxEvent event, Throwable error) {
        Throwable root = rootCause(error);
        String message = root.getClass().getSimpleName() + ": " + root.getMessage();
        if (event.retryCount() + 1 >= maxRetryAttempts) {
            return event.dead("PUBLISH_FAILED", message);
        }
        long delaySeconds = Math.min(300L, 1L << Math.min(event.retryCount() + 1, 8));
        return event.failed(Instant.now().plus(Duration.ofSeconds(delaySeconds)), "PUBLISH_FAILED", message);
    }

    private Throwable rootCause(Throwable error) {
        Throwable current = error;
        while (current.getCause() != null) {
            current = current.getCause();
        }
        return current;
    }

    private String serialize(OutboxEvent event) throws JsonProcessingException {
        return objectMapper.writeValueAsString(event);
    }

    private boolean finish(RoutedOutboxEvent routed, OutboxEvent outcome) {
        boolean won = shardRoutingOperations.withWritablePhysicalKey(scanLogicalTable, routed.key(),
                () -> outboxRepository.finishClaim(routed.token(), outcome), false);
        String metric = !won
                ? "emall.outbox.claim.lost"
                : outcome.status() == com.emall.common.event.OutboxStatus.PUBLISHED
                        ? BusinessMetricNames.OUTBOX_PUBLISHED
                        : BusinessMetricNames.OUTBOX_FAILED;
        businessMetrics.increment(metric, "service", serviceName, "topic", topic);
        return won;
    }

    private record RoutedOutboxEvent(String key, String token, OutboxEvent event) {
    }

    private record ShardBatch(int rescheduled, List<OutboxEvent> events) {
        private static final ShardBatch EMPTY = new ShardBatch(0, List.of());
    }
}
