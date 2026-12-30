package com.emall.migration;

import java.time.Duration;

// Flyway callbacks and physical table upgrades run on the same worker as the target.
final class MigrationDeadline {
    private static final ThreadLocal<MigrationDeadline> CURRENT = new ThreadLocal<>();
    private final long endNanos;
    private volatile boolean canceled;

    MigrationDeadline(Duration timeout) {
        endNanos = System.nanoTime() + timeout.toNanos();
    }

    long remainingNanos() {
        return endNanos - System.nanoTime();
    }

    void cancel() {
        canceled = true;
    }

    void run(Runnable action) {
        CURRENT.set(this);
        try {
            check();
            action.run();
            check();
        } finally {
            CURRENT.remove();
        }
    }

    static void check() {
        var deadline = CURRENT.get();
        if (Thread.currentThread().isInterrupted()
                || deadline != null && (deadline.canceled || deadline.remainingNanos() <= 0)) {
            throw new IllegalStateException("migration interrupted or batch deadline exceeded");
        }
    }
}
