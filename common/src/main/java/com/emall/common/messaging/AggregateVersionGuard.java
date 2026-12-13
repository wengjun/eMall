package com.emall.common.messaging;

import com.emall.common.event.OutboxEvent;
import java.util.function.Function;

public interface AggregateVersionGuard {
    <T> T withClaim(String consumerName, OutboxEvent event, Function<AggregateVersionClaim, T> action);
}
