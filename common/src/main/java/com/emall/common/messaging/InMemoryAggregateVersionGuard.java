package com.emall.common.messaging;

import com.emall.common.event.OutboxEvent;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Function;
import java.util.stream.IntStream;

public class InMemoryAggregateVersionGuard implements AggregateVersionGuard {
    private final ConcurrentMap<String, Long> versions = new ConcurrentHashMap<>();
    private final Object[] stripes = IntStream.range(0, 256).mapToObj(i -> new Object()).toArray();

    @Override
    public <T> T withClaim(String consumerName, OutboxEvent event, Function<AggregateVersionClaim, T> action) {
        String claimId = claimId(consumerName, event);
        synchronized (stripes[Math.floorMod(claimId.hashCode(), stripes.length)]) {
            long previous = versions.getOrDefault(claimId, 0L);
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
            versions.put(claimId, event.aggregateVersion());
            return result;
        }
    }

    private String claimId(String consumerName, OutboxEvent event) {
        return consumerName + ':' + event.aggregateType() + ':' + event.aggregateId();
    }

}
