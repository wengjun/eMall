package com.emall.common.messaging;

import com.emall.common.event.OutboxEvent;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.stream.IntStream;

public class InMemoryAggregateVersionGuard implements AggregateVersionGuard {
    private record Version(long value, Long owner) {
    }

    private final ConcurrentMap<String, Version> versions = new ConcurrentHashMap<>();
    private final Object[] stripes = IntStream.range(0, 256).mapToObj(i -> new Object()).toArray();

    @Override
    public <T> T withClaim(String consumerName, OutboxEvent event, MessageReceiptKey key,
            Function<AggregateVersionClaim, T> action) {
        String claimId = claimId(consumerName, event);
        synchronized (stripes[Math.floorMod(claimId.hashCode(), stripes.length)]) {
            Version current = versions.get(claimId);
            if (current != null) {
                key.checkOwner(current.owner());
            }
            long previous = current == null ? 0L : current.value();
            if (event.aggregateVersion() == 0) {
                return action.apply(AggregateVersionClaim.unsequenced(claimId, event.eventId(), previous));
            }
            if (previous >= event.aggregateVersion()) {
                return action.apply(
                        AggregateVersionClaim.rejected(claimId, event.eventId(), previous, event.aggregateVersion()));
            }
            if (previous > 0 && event.aggregateVersion() != previous + 1) {
                throw new EventVersionGapException(claimId, previous, event.aggregateVersion());
            }
            T result = action.apply(new AggregateVersionClaim(claimId, event.eventId(), previous,
                    event.aggregateVersion(), previous == 0, true));
            versions.put(claimId,
                    new Version(event.aggregateVersion(), current == null ? key.shardOwner() : current.owner()));
            return result;
        }
    }

    private String claimId(String consumerName, OutboxEvent event) {
        return consumerName + ':' + event.aggregateType() + ':' + event.aggregateId();
    }

}
