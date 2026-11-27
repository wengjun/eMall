package com.emall.order.repository;

import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

public record CompensationCandidate(long orderId, int attempts) {
    public Duration delay() {
        long base = 5L << Math.min(attempts, 6);
        return Duration.ofSeconds(base + ThreadLocalRandom.current().nextLong(base));
    }
}
