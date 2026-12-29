package com.emall.governance.recovery;

import java.time.Clock;
import java.time.Instant;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class AdaptiveRecoveryController {
    private final AdaptiveRecoveryPolicy policy;
    private final Clock clock;
    private DownstreamState state = DownstreamState.CLOSED;
    private Instant nextWindow = Instant.MIN;
    private long generation;
    private int failures;
    private int successes;
    private int windowSuccesses;
    private int probes;
    private int admitted;
    private double ratio = 1;

    public AdaptiveRecoveryController(AdaptiveRecoveryPolicy policy) {
        this(policy, Clock.systemUTC());
    }

    public AdaptiveRecoveryController(AdaptiveRecoveryPolicy policy, Clock clock) {
        this.policy = policy;
        this.clock = clock;
    }

    public <T> T execute(boolean priority, Supplier<T> call, Predicate<T> healthy, Supplier<T> rejected) {
        Ticket ticket = acquire(priority);
        if (ticket == null) {
            return rejected.get();
        }
        boolean success = false;
        try {
            T result = call.get();
            success = healthy.test(result);
            return result;
        } finally {
            finish(ticket, success);
        }
    }

    public Permit tryAcquire(boolean priority) {
        Ticket ticket = acquire(priority);
        return ticket == null ? null : new Permit(ticket);
    }

    // A canceled asynchronous request releases its probe without voting on
    // downstream health.
    public final class Permit implements AutoCloseable {
        private Ticket ticket;

        private Permit(Ticket ticket) {
            this.ticket = ticket;
        }

        public synchronized void complete(boolean success) {
            if (ticket != null) {
                finish(ticket, success);
                ticket = null;
            }
        }

        @Override
        public synchronized void close() {
            if (ticket != null) {
                finish(ticket, null);
                ticket = null;
            }
        }
    }

    private synchronized Ticket acquire(boolean priority) {
        Instant now = clock.instant();
        if (state == DownstreamState.OPEN) {
            if (now.isBefore(nextWindow)) {
                return null;
            }
            state = DownstreamState.HALF_OPEN;
            ratio = policy.halfOpenInitialTrafficRatio();
            resetWindow(now);
        }
        if (state == DownstreamState.HALF_OPEN && !now.isBefore(nextWindow)) {
            if (probes > 0) {
                return null;
            }
            // Do not promote while a probe is still slow or has not produced evidence.
            if (windowSuccesses > 0) {
                if (ratio >= 1 && successes >= policy.successThreshold()) {
                    state = DownstreamState.CLOSED;
                    generation++;
                } else {
                    ratio = Math.min(1, ratio + policy.halfOpenTrafficStep());
                }
            }
            resetWindow(now);
        }
        if (state == DownstreamState.CLOSED) {
            return new Ticket(generation, false, 0);
        }
        int concurrency = Math.max(2, (int) Math.ceil(policy.probeConcurrency() * ratio));
        int rate = Math.max(2, (int) Math.ceil(policy.probesPerWindow() * ratio));
        int reserved = priority ? 0 : 1;
        if (probes >= concurrency - reserved || admitted >= rate - reserved) {
            return null;
        }
        admitted++;
        probes++;
        return new Ticket(generation, true, System.nanoTime());
    }

    private synchronized void finish(Ticket ticket, Boolean success) {
        if (ticket.generation() != generation) {
            return;
        }
        if (ticket.probe()) {
            probes--;
        }
        if (success == null) {
            return;
        }
        if (ticket.probe() && System.nanoTime() - ticket.started() > policy.maxProbeLatency().toNanos()) {
            success = false;
        }
        if (success) {
            failures = 0;
            if (ticket.probe()) {
                successes++;
                windowSuccesses++;
            }
        } else if (ticket.probe() || ++failures >= policy.failureThreshold()) {
            generation++;
            state = DownstreamState.OPEN;
            nextWindow = clock.instant().plus(policy.openDuration());
            ratio = 0;
            successes = 0;
            failures = 0;
            probes = 0;
        }
    }

    private void resetWindow(Instant now) {
        nextWindow = now.plus(policy.observationWindow());
        admitted = 0;
        windowSuccesses = 0;
    }

    public synchronized DownstreamState state() {
        return state;
    }

    public synchronized double allowedTrafficRatio() {
        return ratio;
    }

    private record Ticket(long generation, boolean probe, long started) {
    }
}
