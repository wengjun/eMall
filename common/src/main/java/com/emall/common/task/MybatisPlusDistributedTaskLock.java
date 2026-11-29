package com.emall.common.task;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import java.time.Duration;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;

public class MybatisPlusDistributedTaskLock implements DistributedTaskLock {
    private final ScheduledTaskLockMapper taskLockMapper;
    private final String ownerId;

    public MybatisPlusDistributedTaskLock(ScheduledTaskLockMapper taskLockMapper, String ownerId) {
        this.taskLockMapper = taskLockMapper;
        this.ownerId = ownerId;
    }

    @Override
    public Optional<Lease> tryLock(String lockName, Duration ttl) {
        Lease lease = Lease.create(lockName, ownerId);
        long micros = micros(ttl);
        int changed = taskLockMapper.update(null, extend(lockName, micros).set("owner_id", lease.ownerToken())
                .apply("locked_until <= CURRENT_TIMESTAMP(6)"));
        if (changed == 1) {
            return Optional.of(lease);
        }
        try {
            return taskLockMapper.insertLease(lockName, lease.ownerToken(), micros) == 1
                    ? Optional.of(lease)
                    : Optional.empty();
        } catch (DuplicateKeyException ex) {
            return Optional.empty();
        }
    }

    @Override
    public boolean renew(Lease lease, Duration ttl) {
        return taskLockMapper.update(null, extend(lease.name(), micros(ttl)).eq("owner_id", lease.ownerToken())
                .apply("locked_until > CURRENT_TIMESTAMP(6)")) == 1;
    }

    @Override
    public void unlock(Lease lease) {
        taskLockMapper.update(null,
                new UpdateWrapper<ScheduledTaskLockRecord>()
                        .setSql("locked_until = CURRENT_TIMESTAMP(6), updated_at = CURRENT_TIMESTAMP(6)")
                        .eq("lock_name", lease.name()).eq("owner_id", lease.ownerToken()));
    }

    private UpdateWrapper<ScheduledTaskLockRecord> extend(String name, long micros) {
        return new UpdateWrapper<ScheduledTaskLockRecord>()
                .setSql("locked_until = TIMESTAMPADD(MICROSECOND, {0}, CURRENT_TIMESTAMP(6))", micros)
                .setSql("updated_at = CURRENT_TIMESTAMP(6)").eq("lock_name", name);
    }

    private long micros(Duration ttl) {
        long micros = ttl.toNanos() / 1000;
        if (micros <= 0) {
            throw new IllegalArgumentException("lease TTL must be at least one microsecond");
        }
        return micros;
    }
}
