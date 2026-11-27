package com.emall.common.idempotency;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class InMemoryIdempotencyRepository implements IdempotencyRepository {
    private final ConcurrentMap<String, IdempotencyRecord> records = new ConcurrentHashMap<>();

    @Override
    public Optional<IdempotencyRecord> find(String key) {
        return Optional.ofNullable(records.get(key));
    }

    @Override
    public boolean insertProcessing(IdempotencyRecord record) {
        return records.putIfAbsent(record.key(), record) == null;
    }

    @Override
    public boolean replace(IdempotencyRecord expected, IdempotencyRecord record) {
        return records.replace(expected.key(), expected, record);
    }

    @Override
    public int deleteExpired(Instant now, int limit) {
        List<IdempotencyRecord> expired = records.values().stream()
                .filter(record -> record.expiresAt() != null && !record.expiresAt().isAfter(now))
                .filter(record -> !record.processingLockActive(now))
                .sorted(Comparator.comparing(IdempotencyRecord::expiresAt)).limit(limit).toList();
        return (int) expired.stream().filter(record -> records.remove(record.key(), record)).count();
    }
}
