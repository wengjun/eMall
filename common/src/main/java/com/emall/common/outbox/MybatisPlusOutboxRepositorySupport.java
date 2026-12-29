package com.emall.common.outbox;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import com.emall.common.persistence.BoundedQuery;
import com.emall.common.sharding.ShardWriteFencedException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.DeserializationFeature;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.annotation.Transactional;

public abstract class MybatisPlusOutboxRepositorySupport implements OutboxRepository {
    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };

    private final OutboxEventMapper outboxEventMapper;
    private final ObjectMapper objectMapper;
    private final ObjectReader payloadReader;
    private final OutboxScanPosition.Cursors claims = new OutboxScanPosition.Cursors();
    private final OutboxScanPosition.Cursors retries = new OutboxScanPosition.Cursors();

    protected MybatisPlusOutboxRepositorySupport(OutboxEventMapper outboxEventMapper, ObjectMapper objectMapper) {
        this.outboxEventMapper = outboxEventMapper;
        this.objectMapper = objectMapper;
        this.payloadReader =
                objectMapper.readerFor(PAYLOAD_TYPE).with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    }

    @Override
    @Transactional
    public OutboxEvent save(OutboxEvent event) {
        OutboxRepository.requireNew(event);
        if (event.aggregateVersion() > 0) {
            return OutboxRepository.requireSameAppend(event, existingAppend(event.eventId()));
        }
        OutboxEventRecord record = toRecord(event);
        try {
            if (outboxEventMapper.insert(record) != 1) {
                throw new DataAccessResourceFailureException("outbox insert was not acknowledged");
            }
        } catch (DuplicateKeyException ex) {
            OutboxEvent existing = existingAppend(event.eventId());
            if (existing == null) {
                throw ex;
            }
            return OutboxRepository.requireSameAppend(event, existing);
        }
        return assignAggregateVersion(event);
    }

    private OutboxEvent existingAppend(String eventId) {
        OutboxEventRecord existing = outboxEventMapper.selectById(eventId);
        if (existing == null) {
            // A repeatable-read snapshot can predate the concurrent winner.
            existing = outboxEventMapper
                    .selectOne(new QueryWrapper<OutboxEventRecord>().eq("event_id", eventId).last("FOR UPDATE"));
        }
        return existing == null ? null : toDomain(existing);
    }

    @Override
    public List<OutboxEvent> claimPublishable(String ownerId, Instant now, Duration leaseTtl, int limit) {
        LocalDateTime currentTime = databaseTime(now);
        long micros = leaseTtl.toNanos() / 1000;
        if (micros < 1) {
            throw new IllegalArgumentException("outbox lease must be at least one microsecond");
        }
        // The local send deadline starts before the database lease, not after the claim
        // round trip.
        Instant sendDeadline = now.plus(micros, java.time.temporal.ChronoUnit.MICROS);
        int size = BoundedQuery.limit(limit);
        var cursor = claims.current();
        var candidates = cursor == null
                ? outboxEventMapper.selectPublishableHeads(currentTime, size)
                : outboxEventMapper.selectPublishableHeadsAfter(currentTime, size, cursor);
        boolean fenced = false;
        List<OutboxEvent> claimed = new ArrayList<>();
        for (OutboxEventRecord candidate : candidates) {
            int updated = updateUnlessFenced(new UpdateWrapper<OutboxEventRecord>()
                    .set("status", OutboxStatus.PROCESSING.name()).set("claimed_by", ownerId)
                    .setSql("claimed_until=TIMESTAMPADD(MICROSECOND,{0},CURRENT_TIMESTAMP(6))", micros)
                    .set("updated_at", currentTime).eq("event_id", candidate.getEventId())
                    .and(wrapper -> wrapper.in("status", OutboxStatus.NEW.name(), OutboxStatus.FAILED.name())
                            .le("next_retry_at", currentTime).or().eq("status", OutboxStatus.PROCESSING.name())
                            .apply("claimed_until<=CURRENT_TIMESTAMP(6)")));
            if (updated < 0) {
                fenced = true;
            } else if (updated == 1) {
                OutboxEventRecord current = outboxEventMapper.selectById(candidate.getEventId());
                if (current != null && ownerId.equals(current.getClaimedBy())
                        && OutboxStatus.PROCESSING.name().equals(current.getStatus())) {
                    claimed.add(toDomain(current).claimed(ownerId, sendDeadline));
                }
            }
        }
        claims.advance(cursor, candidates, size, fenced);
        return claimed;
    }

    @Override
    public boolean finishClaim(String token, OutboxEvent outcome) {
        OutboxRepository.requireOutcome(token, outcome);
        return updateUnlessFenced(new UpdateWrapper<OutboxEventRecord>().set("status", outcome.status().name())
                .set("retry_count", outcome.retryCount()).set("next_retry_at", databaseTime(outcome.nextRetryAt()))
                .set("claimed_by", null).set("claimed_until", null)
                .set("published_at", databaseTime(outcome.publishedAt())).set("error_code", outcome.errorCode())
                .set("last_error", outcome.lastError()).set("updated_at", databaseTime(outcome.updatedAt()))
                .eq("event_id", outcome.eventId()).eq("status", OutboxStatus.PROCESSING.name())
                .eq("claimed_by", token)) == 1;
    }

    @Override
    public List<OutboxEvent> findPublishable(Instant now, int limit) {
        return outboxEventMapper.selectPublishableHeads(databaseTime(now), BoundedQuery.limit(limit)).stream()
                .map(this::toDomain).toList();
    }

    @Override
    public int rescheduleFailed(Instant now, int limit) {
        LocalDateTime retryTime = databaseTime(now);
        int size = BoundedQuery.limit(limit);
        var after = retries.current();
        if (after == null) {
            int changed = updateUnlessFenced(
                    retryUpdate(retryTime).orderByAsc("created_at", "event_id").last("LIMIT " + size));
            if (changed >= 0) {
                return changed;
            }
        }
        // A trigger rejection rolls back the entire bulk update. Retry only this
        // bounded page by primary key.
        var query = new QueryWrapper<OutboxEventRecord>().select("event_id", "created_at", "shard_id")
                .eq("status", OutboxStatus.FAILED.name()).gt("next_retry_at", retryTime);
        if (after != null) {
            query.and(w -> w.gt("created_at", after.createdAt())
                    .or(n -> n.eq("created_at", after.createdAt()).gt("event_id", after.eventId())));
        }
        var page = outboxEventMapper.selectList(query.orderByAsc("created_at", "event_id").last("LIMIT " + size));
        int resumed = 0;
        for (var record : page) {
            if (updateUnlessFenced(retryUpdate(retryTime).eq("event_id", record.getEventId())) == 1) {
                resumed++;
            }
        }
        retries.advance(after, page, size, true);
        return resumed;
    }

    private UpdateWrapper<OutboxEventRecord> retryUpdate(LocalDateTime retryTime) {
        return new UpdateWrapper<OutboxEventRecord>().set("next_retry_at", retryTime).set("updated_at", retryTime)
                .eq("status", OutboxStatus.FAILED.name()).gt("next_retry_at", retryTime);
    }

    private int updateUnlessFenced(UpdateWrapper<OutboxEventRecord> update) {
        try {
            return outboxEventMapper.update(null, update);
        } catch (RuntimeException failure) {
            if (!ShardWriteFencedException.isDatabaseFence(failure)) {
                throw failure;
            }
            return -1;
        }
    }

    private OutboxEventRecord toRecord(OutboxEvent event) {
        OutboxEventRecord record = new OutboxEventRecord();
        record.setEventId(event.eventId());
        record.setAggregateType(event.aggregateType());
        record.setAggregateId(event.aggregateId());
        record.setEventType(event.eventType());
        record.setSchemaVersion(event.schemaVersion());
        record.setAggregateVersion(event.aggregateVersion());
        record.setProducer(event.producer());
        record.setProducerVersion(event.producerVersion());
        record.setOccurredAt(databaseTime(event.occurredAt()));
        record.setTraceId(event.traceId());
        record.setCorrelationId(event.correlationId());
        record.setShardId(event.shardId());
        record.setPayload(serialize(event.payload()));
        record.setStatus(event.status().name());
        record.setRetryCount(event.retryCount());
        record.setNextRetryAt(databaseTime(event.nextRetryAt()));
        record.setClaimedBy(event.claimedBy());
        record.setClaimedUntil(databaseTime(event.claimedUntil()));
        record.setPublishedAt(databaseTime(event.publishedAt()));
        record.setErrorCode(event.errorCode());
        record.setLastError(event.lastError());
        record.setCreatedAt(databaseTime(event.createdAt()));
        record.setUpdatedAt(databaseTime(event.updatedAt()));
        return record;
    }

    private OutboxEvent toDomain(OutboxEventRecord record) {
        return new OutboxEvent(record.getEventId(), record.getAggregateType(), record.getAggregateId(),
                record.getEventType(), record.getSchemaVersion() == null ? 1 : record.getSchemaVersion(),
                record.getAggregateVersion() == null ? 0L : record.getAggregateVersion(), record.getProducer(),
                record.getProducerVersion(), domainTime(record.getOccurredAt()), record.getTraceId(),
                record.getCorrelationId(), deserialize(record.getPayload()), OutboxStatus.valueOf(record.getStatus()),
                record.getRetryCount(), domainTime(record.getNextRetryAt()), domainTime(record.getCreatedAt()),
                domainTime(record.getUpdatedAt()), record.getShardId() == null ? 0 : record.getShardId(),
                record.getClaimedBy(), domainTime(record.getClaimedUntil()), domainTime(record.getPublishedAt()),
                record.getErrorCode(), record.getLastError());
    }

    private OutboxEvent assignAggregateVersion(OutboxEvent event) {
        String aggregateKey = event.aggregateType() + ':' + event.aggregateId();
        outboxEventMapper.advanceAggregateVersion(aggregateKey, databaseTime(event.createdAt()));
        Long version = outboxEventMapper.currentAggregateVersion(aggregateKey);
        if (version == null || version <= 0) {
            throw new DataAccessResourceFailureException("failed to allocate outbox aggregate version");
        }
        int updated = outboxEventMapper.update(null, new UpdateWrapper<OutboxEventRecord>()
                .set("aggregate_version", version).eq("event_id", event.eventId()).eq("aggregate_version", 0));
        if (updated != 1) {
            throw new DataAccessResourceFailureException("failed to persist outbox aggregate version");
        }
        return event.withAggregateVersion(version);
    }

    private String serialize(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException ex) {
            throw new DataAccessResourceFailureException("failed to serialize outbox payload", ex);
        }
    }

    private Map<String, Object> deserialize(String payload) {
        try {
            return payloadReader.readValue(payload);
        } catch (JsonProcessingException ex) {
            throw new DataAccessResourceFailureException("failed to deserialize outbox payload", ex);
        }
    }

    private LocalDateTime databaseTime(Instant instant) {
        return instant == null ? null : LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }

    private Instant domainTime(LocalDateTime time) {
        return time == null ? null : time.toInstant(ZoneOffset.UTC);
    }
}
