package com.emall.common.web;

import java.util.function.LongSupplier;

final class DownstreamRetryBudget {
    private final int capacity;
    private final int rate;
    private final LongSupplier clock;
    private long last;
    private double tokens;

    DownstreamRetryBudget(int capacity, int rate, LongSupplier clock) {
        if (capacity < 0 || rate < 0) {
            throw new IllegalArgumentException("retry budget limits cannot be negative");
        }
        this.capacity = capacity;
        this.rate = rate;
        this.clock = clock;
        tokens = capacity;
        last = clock.getAsLong();
    }

    synchronized boolean tryAcquire() {
        long now = clock.getAsLong();
        tokens = Math.min(capacity, tokens + (now - last) / 1_000_000_000.0 * rate);
        last = now;
        if (tokens < 1) {
            return false;
        }
        tokens--;
        return true;
    }
}
