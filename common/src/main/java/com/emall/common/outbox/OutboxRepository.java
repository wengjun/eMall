package com.emall.common.outbox;

import com.emall.common.event.OutboxEvent;
import com.emall.common.event.OutboxStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

public interface OutboxRepository {
    OutboxEvent save(OutboxEvent event);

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
