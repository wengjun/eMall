package com.emall.common.messaging;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import org.springframework.dao.DuplicateKeyException;

public abstract class MybatisPlusProcessedMessageRepositorySupport implements ProcessedMessageRepository {
    private final BaseMapper<ProcessedMessageRecord> processedMessageMapper;
    private final Clock clock;

    protected MybatisPlusProcessedMessageRepositorySupport(BaseMapper<ProcessedMessageRecord> processedMessageMapper) {
        this(processedMessageMapper, Clock.systemUTC());
    }

    protected MybatisPlusProcessedMessageRepositorySupport(BaseMapper<ProcessedMessageRecord> processedMessageMapper,
            Clock clock) {
        this.processedMessageMapper = processedMessageMapper;
        this.clock = clock;
    }

    @Override
    public boolean markProcessing(MessageReceiptKey key) {
        ProcessedMessageRecord record = new ProcessedMessageRecord();
        record.setMessageId(key.messageId());
        record.setShardOwner(key.shardOwner());
        LocalDateTime now = now();
        record.setProcessedAt(now);
        record.setStatus(ProcessedMessageStatus.PROCESSING.name());
        record.setRetryCount(0);
        record.setUpdatedAt(now);
        try {
            processedMessageMapper.insert(record);
            return true;
        } catch (DuplicateKeyException ex) {
            if (reclaimFailed(key, now)) {
                return true;
            }
            var existing = lockedReceipt(key);
            if (ProcessedMessageStatus.DEAD.name().equals(existing.getStatus())) {
                // A terminal database receipt is not a broker acknowledgment of the dead
                // letter.
                throw new DeadMessageException(key.messageId(), null);
            }
            return false;
        }
    }

    @Override
    public void markProcessed(MessageReceiptKey key) {
        LocalDateTime now = now();
        int changed = processedMessageMapper.update(null,
                receipt(key).set("status", ProcessedMessageStatus.PROCESSED.name()).set("processed_at", now)
                        .set("last_error_code", null).set("last_error", null).set("updated_at", now)
                        .eq("status", ProcessedMessageStatus.PROCESSING.name()));
        if (changed != 1) {
            throw new IllegalStateException("message claim changed before completion");
        }
    }

    @Override
    public int markFailed(MessageReceiptKey key, String errorCode, String lastError) {
        LocalDateTime now = now();
        int updated = recordRetry(key, errorCode, lastError, now);
        if (updated == 0) {
            insertFirstFailure(key, errorCode, lastError, now);
        }
        ProcessedMessageRecord current = lockedReceipt(key);
        return current.getRetryCount() == null ? 1 : current.getRetryCount();
    }

    @Override
    public void markDead(MessageReceiptKey key, String errorCode, String lastError) {
        LocalDateTime now = now();
        processedMessageMapper.update(null,
                receipt(key).set("status", ProcessedMessageStatus.DEAD.name()).set("last_error_code", errorCode)
                        .set("last_error", lastError).set("dead_at", now).set("updated_at", now)
                        .eq("status", ProcessedMessageStatus.FAILED.name()));
    }

    private boolean reclaimFailed(MessageReceiptKey key, LocalDateTime now) {
        LocalDateTime expiredProcessing = now.minusMinutes(5);
        return processedMessageMapper.update(null,
                receipt(key).set("status", ProcessedMessageStatus.PROCESSING.name()).set("updated_at", now)

                        .and(wrapper -> wrapper.eq("status", ProcessedMessageStatus.FAILED.name())
                                .or(nested -> nested.eq("status", ProcessedMessageStatus.PROCESSING.name())
                                        .le("updated_at", expiredProcessing)))) == 1;
    }

    private void insertFirstFailure(MessageReceiptKey key, String errorCode, String lastError, LocalDateTime now) {
        ProcessedMessageRecord failed = new ProcessedMessageRecord();
        failed.setMessageId(key.messageId());
        failed.setShardOwner(key.shardOwner());
        failed.setProcessedAt(now);
        failed.setStatus(ProcessedMessageStatus.FAILED.name());
        failed.setRetryCount(1);
        failed.setLastErrorCode(errorCode);
        failed.setLastError(lastError);
        failed.setUpdatedAt(now);
        try {
            processedMessageMapper.insert(failed);
        } catch (DuplicateKeyException ex) {
            recordRetry(key, errorCode, lastError, now);
        }
    }

    private int recordRetry(MessageReceiptKey key, String errorCode, String lastError, LocalDateTime now) {
        return processedMessageMapper.update(null,
                receipt(key).set("status", ProcessedMessageStatus.FAILED.name())
                        .setSql("retry_count = COALESCE(retry_count, 0) + 1").set("last_error_code", errorCode)
                        .set("last_error", lastError).set("updated_at", now)
                        .in("status", ProcessedMessageStatus.PROCESSING.name(), ProcessedMessageStatus.FAILED.name()));
    }

    private ProcessedMessageRecord lockedReceipt(MessageReceiptKey key) {
        var current = processedMessageMapper.selectOne(
                new QueryWrapper<ProcessedMessageRecord>().eq("message_id", key.messageId()).last("FOR UPDATE"));
        if (current == null) {
            throw new IllegalStateException("message receipt disappeared");
        }
        key.checkOwner(current.getShardOwner());
        return current;
    }

    private UpdateWrapper<ProcessedMessageRecord> receipt(MessageReceiptKey key) {
        var update = new UpdateWrapper<ProcessedMessageRecord>().eq("message_id", key.messageId());
        if (key.shardOwner() == null) {
            return update.isNull("shard_owner");
        }
        return update.and(w -> w.eq("shard_owner", key.shardOwner()).or().isNull("shard_owner"));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
