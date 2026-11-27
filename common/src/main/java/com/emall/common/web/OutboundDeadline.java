package com.emall.common.web;

import java.time.Duration;

/**
 * Nested synchronous calls inherit the earlier deadline. Never trust a
 * client-supplied deadline.
 */
public final class OutboundDeadline implements AutoCloseable {
    private static final ThreadLocal<Long> CURRENT = new ThreadLocal<>();
    private final Long previous;

    private OutboundDeadline(Duration timeout) {
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("total timeout must be positive");
        }
        previous = CURRENT.get();
        long now = System.nanoTime();
        long remaining = timeout.toNanos();
        CURRENT.set(now + (previous == null ? remaining : Math.min(previous - now, remaining)));
    }

    public static OutboundDeadline start(Duration timeout) {
        return new OutboundDeadline(timeout);
    }

    static long remainingNanos() {
        return Math.max(0, CURRENT.get() - System.nanoTime());
    }

    public static long remainingMillis(long maximum) {
        return CURRENT.get() == null ? maximum : Math.min(maximum, remainingNanos() / 1_000_000);
    }

    @Override
    public void close() {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }
}
