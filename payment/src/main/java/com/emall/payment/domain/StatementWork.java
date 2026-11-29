package com.emall.payment.domain;

public record StatementWork(PaymentChannelStatement statement, long previousAttempts) {
    private static final long REVIEW_THRESHOLD = 12;

    public StatementWork {
        if (statement == null || previousAttempts < 0) {
            throw new IllegalArgumentException("invalid statement work");
        }
    }

    public long claimedAttempt() {
        return Math.incrementExact(previousAttempts);
    }

    public int retryDelaySeconds() {
        int base = Math.min(1500, 30 << (int) Math.min(previousAttempts, 6));
        int jitter =
                Math.floorMod(Long.hashCode(statement.statementId()) ^ Long.hashCode(previousAttempts), base / 5 + 1);
        return base + jitter;
    }

    public boolean needsReviewOnFailure() {
        return claimedAttempt() >= REVIEW_THRESHOLD;
    }
}
