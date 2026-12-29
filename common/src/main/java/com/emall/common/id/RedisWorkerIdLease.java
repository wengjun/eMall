package com.emall.common.id;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

final class RedisWorkerIdLease implements WorkerIdLease {
    private static final int MAXIMUM_WORKERS = 1024;
    private static final int MAX_DIRECTORY_ATTEMPTS = 8;
    private static final String KEY_PREFIX = "emall:id:worker:";
    private static final DefaultRedisScript<Long> DROP_REJECTED_CLAIM = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('DEL', KEYS[1])
            end
            return 0
            """, Long.class);
    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) == ARGV[1] then
                return redis.call('PEXPIRE', KEYS[1], ARGV[2])
            end
            return 0
            """, Long.class);
    private final StringRedisTemplate redisTemplate;
    private final UUID holder = UUID.randomUUID();
    private final String owner = holder.toString();
    private final WorkerWindowAuthority authority;
    private final LongSupplier ticker;
    private final Duration leaseTtl;
    private final Duration renewInterval;
    private final long workerId;
    private final ScheduledExecutorService renewalExecutor;
    private volatile Permit permit;
    private final AtomicBoolean closed = new AtomicBoolean();

    RedisWorkerIdLease(StringRedisTemplate redisTemplate, WorkerWindowAuthority authority,
            SnowflakeIdProperties properties) {
        this(redisTemplate, authority, properties, System::nanoTime);
    }

    RedisWorkerIdLease(StringRedisTemplate redisTemplate, WorkerWindowAuthority authority,
            SnowflakeIdProperties properties, LongSupplier ticker) {
        this.ticker = ticker;
        this.redisTemplate = redisTemplate;
        this.authority = Objects.requireNonNull(authority);
        this.leaseTtl = properties.getLeaseTtl();
        this.renewInterval = properties.getRenewInterval();
        validateDurations();
        this.workerId = allocate(properties.getWorkerId());
        ThreadFactory threadFactory = runnable -> {
            Thread thread = new Thread(runnable, "snowflake-worker-lease-renewal");
            thread.setDaemon(true);
            return thread;
        };
        this.renewalExecutor = Executors.newSingleThreadScheduledExecutor(threadFactory);
        long intervalMillis = properties.getRenewInterval().toMillis();
        renewalExecutor.scheduleWithFixedDelay(this::renewSafely, intervalMillis, intervalMillis,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public long workerId() {
        return workerId;
    }

    @Override
    public void assertValid() {
        currentPermit();
    }

    @Override
    public void assertValidAt(long timestamp) {
        if (!currentPermit().window().contains(timestamp)) {
            throw new IllegalStateException("Timestamp is outside the Snowflake worker window");
        }
    }

    private Permit currentPermit() {
        Permit current = permit;
        if (closed.get() || current == null || ticker.getAsLong() - current.deadlineNanos() >= 0) {
            throw new IllegalStateException("Snowflake worker lease is no longer valid");
        }
        return current;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            renewalExecutor.shutdownNow();
            // Let the key expire instead of releasing it immediately. The cooldown prevents
            // same-millisecond ID reuse.
        }
    }

    private long allocate(Long requestedWorkerId) {
        if (requestedWorkerId != null && (requestedWorkerId < 0 || requestedWorkerId >= MAXIMUM_WORKERS)) {
            throw new IllegalArgumentException("workerId must be between 0 and 1023");
        }
        int start = requestedWorkerId == null
                ? Math.floorMod(owner.hashCode(), MAXIMUM_WORKERS)
                : requestedWorkerId.intValue();
        int candidates = requestedWorkerId == null ? MAXIMUM_WORKERS : 1;
        int attempts = 0;
        for (int offset = 0; offset < candidates && attempts < MAX_DIRECTORY_ATTEMPTS; offset++) {
            int candidate = (start + offset) % MAXIMUM_WORKERS;
            long requestStartedAt = ticker.getAsLong();
            String key = KEY_PREFIX + candidate;
            if (!Boolean.TRUE.equals(redisTemplate.opsForValue().setIfAbsent(key, owner, leaseTtl))) {
                continue;
            }
            attempts++;
            if (authorize(candidate, requestStartedAt)) {
                return candidate;
            }
            // A promoted replica may have lost many keys. Bound requests to the directory.
            redisTemplate.execute(DROP_REJECTED_CLAIM, List.of(key), owner);
        }
        if (requestedWorkerId != null) {
            throw new IllegalStateException("Configured Snowflake worker ID is already leased: " + requestedWorkerId);
        }
        throw new IllegalStateException("No Snowflake worker window granted within the allocation budget");
    }

    void renewSafely() {
        if (closed.get()) {
            return;
        }
        try {
            long requestStartedAt = ticker.getAsLong();
            Long renewed = redisTemplate.execute(RENEW_SCRIPT, List.of(KEY_PREFIX + workerId), owner,
                    Long.toString(leaseTtl.toMillis()));
            if (!Objects.equals(renewed, 1L) || !authorize(workerId, requestStartedAt)) {
                permit = null;
            }
        } catch (RuntimeException ignored) {
            // A timeout never extends the previously acknowledged window.
        }
    }

    private boolean authorize(long candidate, long requestStartedAt) {
        long now = System.currentTimeMillis();
        long deadline = requestStartedAt + leaseTtl.minus(renewInterval).toNanos();
        var window = new WorkerWindowAuthority.Window(candidate, holder, now, now + leaseTtl.toMillis());
        if (!authority.reserve(window)) {
            return false;
        }
        if (ticker.getAsLong() - deadline >= 0) {
            throw new IllegalStateException("Snowflake worker window expired during allocation");
        }
        permit = new Permit(window, deadline);
        return true;
    }

    private void validateDurations() {
        if (leaseTtl.compareTo(Duration.ofMillis(WorkerWindowAuthority.Window.MAX_TTL_MILLIS)) > 0
                || renewInterval.toMillis() < 1 || renewInterval.multipliedBy(2).compareTo(leaseTtl) >= 0) {
            throw new IllegalArgumentException(
                    "Worker lease TTL must be at most 5 minutes; renewal interval must be >= 1 ms and < TTL/2");
        }
    }

    private record Permit(WorkerWindowAuthority.Window window, long deadlineNanos) {
    }
}
