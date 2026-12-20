package com.emall.common.outbox;

import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public interface OutboxRepository {
    OutboxEvent save(OutboxEvent event);

    static void requireNew(OutboxEvent event) {
        if (event.status() != OutboxStatus.NEW || event.aggregateVersion() < 0) {
            throw new IllegalArgumentException("only new events with a nonnegative version may be appended");
        }
    }

    static OutboxEvent requireSameAppend(OutboxEvent requested, OutboxEvent stored) {
        if (stored == null) {
            throw new IllegalArgumentException("a new event cannot supply its own aggregate version");
        }
        // Retry metadata can change, but an event ID cannot identify a different
        // business fact.
        if (!Objects.equals(requested.eventId(), stored.eventId())
                || !Objects.equals(requested.aggregateType(), stored.aggregateType())
                || !Objects.equals(requested.aggregateId(), stored.aggregateId())
                || !Objects.equals(requested.eventType(), stored.eventType())
                || !Objects.equals(requested.producer(), stored.producer())
                || requested.schemaVersion() != stored.schemaVersion()
                || requested.aggregateVersion() != 0 && requested.aggregateVersion() != stored.aggregateVersion()
                || !sameValue(requested.payload(), stored.payload())) {
            throw new IllegalStateException("outbox event ID already identifies another business event");
        }
        return stored;
    }

    private static boolean sameValue(Object left, Object right) {
        if (Objects.equals(left, right)) {
            return true;
        }
        // A JSON round trip can change the numeric Java type and decimal scale.
        if (left instanceof Number a && right instanceof Number b) {
            return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
        }
        if (left instanceof Map<?, ?> a && right instanceof Map<?, ?> b) {
            return a.keySet().equals(b.keySet()) && a.keySet().stream().allMatch(k -> sameValue(a.get(k), b.get(k)));
        }
        if (left instanceof List<?> a && right instanceof List<?> b) {
            return a.size() == b.size()
                    && java.util.stream.IntStream.range(0, a.size()).allMatch(i -> sameValue(a.get(i), b.get(i)));
        }
        return false;
    }

    List<OutboxEvent> claimPublishable(String ownerId, Instant now, Duration leaseTtl, int limit);

    boolean finishClaim(String token, OutboxEvent outcome);

    static void requireOutcome(String token, OutboxEvent outcome) {
        if (token == null || token.isBlank() || outcome == null || outcome.status() != OutboxStatus.PUBLISHED
                && outcome.status() != OutboxStatus.FAILED && outcome.status() != OutboxStatus.DEAD) {
            throw new IllegalArgumentException("claim completion requires a token and a publish outcome");
        }
    }

    List<OutboxEvent> findPublishable(Instant now, int limit);

    int rescheduleFailed(Instant now, int limit);
}
