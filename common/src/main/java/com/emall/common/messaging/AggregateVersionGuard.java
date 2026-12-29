package com.emall.common.messaging;

import com.emall.common.event.OutboxEvent;
import java.util.function.Function;

public interface AggregateVersionGuard {
    default <T> T withClaim(String consumerName, OutboxEvent event, Function<AggregateVersionClaim, T> action) {
        return withClaim(consumerName, event, new MessageReceiptKey(event.eventId(), null), action);
    }

    <T> T withClaim(String consumerName, OutboxEvent event, MessageReceiptKey key,
            Function<AggregateVersionClaim, T> action);
}
