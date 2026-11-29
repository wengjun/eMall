package com.emall.common.task;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

public class InMemoryDistributedTaskLock implements DistributedTaskLock {
    private final ConcurrentMap<String, Entry> leases = new ConcurrentHashMap<>();
    private final Clock clock;
    private final String ownerId;

    public InMemoryDistributedTaskLock(Clock clock, String ownerId) {
        this.clock = clock;
        this.ownerId = ownerId;
    }

    @Override
    public synchronized Optional<Lease> tryLock(String lockName, Duration ttl) {
        Instant now = clock.instant();
        Entry current = leases.get(lockName);
        if (current != null && current.lockedUntil().isAfter(now)) {
            return Optional.empty();
        }
        Lease lease = Lease.create(lockName, ownerId);
        leases.put(lockName, new Entry(lease, now.plus(ttl)));
        return Optional.of(lease);
    }

    @Override
    public synchronized boolean renew(Lease lease, Duration ttl) {
        Instant now = clock.instant();
        Entry current = leases.get(lease.name());
        if (current == null || !current.lease().equals(lease) || !current.lockedUntil().isAfter(now)) {
            return false;
        }
        leases.put(lease.name(), new Entry(lease, now.plus(ttl)));
        return true;
    }

    @Override
    public synchronized void unlock(Lease lease) {
        Entry current = leases.get(lease.name());
        if (current != null && current.lease().equals(lease)) {
            leases.remove(lease.name());
        }
    }

    private record Entry(Lease lease, Instant lockedUntil) {
    }
}
