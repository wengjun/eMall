package com.emall.common.sharding;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.web.client.RestClient;

public final class PlacementTestClock {
    private final AtomicLong nanos = new AtomicLong();

    public HttpVirtualShardPlacementProvider client(String endpoint, String token, ShardRoutingProperties properties,
            Duration ttl) {
        return new HttpVirtualShardPlacementProvider(RestClient.builder(), endpoint, token,
                new StaticVirtualShardPlacementProvider(properties), ttl, Duration.ofMinutes(1), nanos::get);
    }

    public void advance(Duration time) {
        nanos.addAndGet(time.toNanos());
    }
}
