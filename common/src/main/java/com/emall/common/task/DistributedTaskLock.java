package com.emall.common.task;

import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import java.util.function.IntSupplier;

public interface DistributedTaskLock {
    record Lease(String name, String ownerToken) {
        public static Lease create(String name, String ownerId) {
            return new Lease(name, ownerId.substring(0, Math.min(128, ownerId.length())) + ":" + UUID.randomUUID());
        }
    }

    Optional<Lease> tryLock(String lockName, Duration ttl);

    boolean renew(Lease lease, Duration ttl);

    void unlock(Lease lease);

    default int executeIfAcquired(String lockName, Duration ttl, IntSupplier task) {
        var acquired = tryLock(lockName, ttl);
        if (acquired.isEmpty()) {
            return 0;
        }
        try {
            return task.getAsInt();
        } finally {
            unlock(acquired.orElseThrow());
        }
    }
}
