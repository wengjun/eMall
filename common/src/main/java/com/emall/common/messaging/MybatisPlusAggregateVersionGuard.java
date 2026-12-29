package com.emall.common.messaging;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.event.OutboxEvent;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.function.Function;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronizationManager;

public class MybatisPlusAggregateVersionGuard implements AggregateVersionGuard {
    private static final int MAXIMUM_CAS_ATTEMPTS = 8;
    private final AggregateVersionRecordMapper mapper;
    private final Clock clock;

    public MybatisPlusAggregateVersionGuard(AggregateVersionRecordMapper mapper) {
        this(mapper, Clock.systemUTC());
    }

    MybatisPlusAggregateVersionGuard(AggregateVersionRecordMapper mapper, Clock clock) {
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public <T> T withClaim(String consumerName, OutboxEvent event, MessageReceiptKey key,
            Function<AggregateVersionClaim, T> action) {
        String claimId = claimId(consumerName, event);
        if (event.aggregateVersion() == 0) {
            if (!TransactionSynchronizationManager.isActualTransactionActive()) {
                throw new IllegalStateException("unsequenced delivery requires a business transaction");
            }
            // Lock even an absent baseline. Do not leave a zero revision for older
            // consumers to observe.
            mapper.lockUnsequenced(record(claimId, consumerName, event, key));
            var locked = mapper.lockedVersion(claimId);
            key.checkOwner(locked.getShardOwner());
            var claim = AggregateVersionClaim.unsequenced(claimId, event.eventId(), locked.getAggregateVersion());
            T result = action.apply(claim);
            mapper.delete(new QueryWrapper<AggregateVersionRecord>().eq("consumer_aggregate_id", claimId)
                    .eq("aggregate_version", 0));
            return result;
        }
        var claim = advanceVersioned(claimId, consumerName, event, key);
        try {
            return action.apply(claim);
        } catch (RuntimeException failure) {
            rollback(claim);
            throw failure;
        }
    }

    private AggregateVersionClaim advanceVersioned(String claimId, String consumerName, OutboxEvent event,
            MessageReceiptKey key) {
        for (int attempt = 0; attempt < MAXIMUM_CAS_ATTEMPTS; attempt++) {
            AggregateVersionRecord current = mapper.selectById(claimId);
            if (current == null) {
                try {
                    mapper.insert(record(claimId, consumerName, event, key));
                    return new AggregateVersionClaim(claimId, event.eventId(), 0L, event.aggregateVersion(), true,
                            true);
                } catch (DuplicateKeyException exception) {
                    continue;
                }
            }
            key.checkOwner(current.getShardOwner());
            if (current.getAggregateVersion() >= event.aggregateVersion()) {
                return AggregateVersionClaim.rejected(claimId, event.eventId(), current.getAggregateVersion(),
                        event.aggregateVersion());
            }
            if (event.aggregateVersion() != current.getAggregateVersion() + 1) {
                throw new EventVersionGapException(claimId, current.getAggregateVersion(), event.aggregateVersion());
            }
            int updated = mapper.update(null,
                    new UpdateWrapper<AggregateVersionRecord>().set("aggregate_version", event.aggregateVersion())
                            .set("event_id", event.eventId()).set("updated_at", now())
                            .eq("consumer_aggregate_id", claimId).isNull(current.getShardOwner() == null, "shard_owner")
                            .eq(current.getShardOwner() != null, "shard_owner", current.getShardOwner())
                            .eq("aggregate_version", current.getAggregateVersion()));
            if (updated == 1) {
                return new AggregateVersionClaim(claimId, event.eventId(), current.getAggregateVersion(),
                        event.aggregateVersion(), false, true);
            }
        }
        throw new IllegalStateException("consumer aggregate version changed too frequently");
    }

    private void rollback(AggregateVersionClaim claim) {
        if (!claim.accepted() || claim.claimedVersion() <= 0) {
            return;
        }
        if (claim.inserted()) {
            mapper.delete(new QueryWrapper<AggregateVersionRecord>().eq("consumer_aggregate_id", claim.claimId())
                    .eq("aggregate_version", claim.claimedVersion()).eq("event_id", claim.eventId()));
            return;
        }
        mapper.update(null,
                new UpdateWrapper<AggregateVersionRecord>().set("aggregate_version", claim.previousVersion())
                        .set("event_id", "rollback").set("updated_at", now())
                        .eq("consumer_aggregate_id", claim.claimId()).eq("aggregate_version", claim.claimedVersion())
                        .eq("event_id", claim.eventId()));
    }

    private AggregateVersionRecord record(String claimId, String consumerName, OutboxEvent event,
            MessageReceiptKey key) {
        AggregateVersionRecord record = new AggregateVersionRecord();
        record.setConsumerAggregateId(claimId);
        record.setShardOwner(key.shardOwner());
        record.setConsumerName(consumerName);
        record.setAggregateType(event.aggregateType());
        record.setAggregateId(event.aggregateId());
        record.setAggregateVersion(event.aggregateVersion());
        record.setEventId(event.eventId());
        record.setUpdatedAt(now());
        return record;
    }

    private String claimId(String consumerName, OutboxEvent event) {
        return consumerName + ':' + event.aggregateType() + ':' + event.aggregateId();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
