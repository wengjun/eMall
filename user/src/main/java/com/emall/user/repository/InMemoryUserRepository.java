package com.emall.user.repository;

import com.emall.user.domain.UserAccount;
import java.util.Optional;
import java.util.Comparator;
import java.util.List;
import java.time.Instant;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.user.domain.UserStatus;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
public class InMemoryUserRepository implements UserRepository {
    private final ConcurrentMap<Long, UserAccount> byId = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> idByMobile = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, Pending> releases = new ConcurrentHashMap<>();
    private final ConcurrentMap<Long, String> completed = new ConcurrentHashMap<>();

    @Override
    public synchronized UserAccount create(UserAccount user) {
        UserAccount current = byId.get(user.userId());
        if (current != null && current.status() != UserStatus.CLOSED && current.mobile().equals(user.mobile())) {
            return current;
        }
        if (current != null || idByMobile.containsKey(user.mobile())) {
            throw new BusinessException(ErrorCode.CONFLICT, "conflicting profile identity or mobile");
        }
        return store(user);
    }

    @Override
    public synchronized UserAccount rename(long userId, String nickname) {
        return store(mutable(userId).rename(nickname));
    }

    @Override
    public synchronized UserAccount changeStatus(long userId, UserStatus status) {
        return store(mutable(userId).changeStatus(status));
    }

    private UserAccount mutable(long userId) {
        var current = findById(userId).orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "user not found"));
        if (current.status() == UserStatus.CLOSED) {
            throw new BusinessException(ErrorCode.CONFLICT, "closed profile cannot be changed");
        }
        return current;
    }

    private UserAccount store(UserAccount user) {
        UserAccount previous = byId.put(user.userId(), user);
        if (previous != null && !previous.mobile().equals(user.mobile())) {
            idByMobile.remove(previous.mobile(), user.userId());
        }
        idByMobile.put(user.mobile(), user.userId());
        return user;
    }

    @Override
    public synchronized UserAccount erase(UserAccount original, String lookupHash) {
        var current = byId.get(original.userId());
        if (current == null || !current.mobile().equals(original.mobile())) {
            throw new BusinessException(ErrorCode.CONFLICT, "profile changed during erasure; retry");
        }
        releases.put(original.userId(),
                new Pending(new MobileRelease(original.userId(), lookupHash), Instant.now(), null));
        completed.remove(original.userId());
        return store(original.erasePersonalData());
    }

    @Override
    public synchronized List<MobileRelease> dueReleases(int limit) {
        return releases.values().stream().filter(entry -> !entry.due().isAfter(Instant.now()))
                .sorted(Comparator.comparing(Pending::due).thenComparingLong(entry -> entry.release().userId()))
                .limit(Math.min(100, Math.max(1, limit))).map(Pending::release).toList();
    }

    @Override
    public synchronized Optional<ReleaseClaim> claimRelease(MobileRelease release) {
        var pending = releases.get(release.userId());
        if (pending == null || !pending.release().equals(release) || pending.due().isAfter(Instant.now())) {
            return Optional.empty();
        }
        var claim = new ReleaseClaim(release, java.util.UUID.randomUUID());
        releases.put(release.userId(), new Pending(release, Instant.now().plusSeconds(60), claim.token()));
        return Optional.of(claim);
    }

    @Override
    public synchronized boolean completeRelease(ReleaseClaim claim) {
        var release = claim.release();
        var current = releases.get(release.userId());
        if (current != null && claim.token().equals(current.token()) && current.due().isAfter(Instant.now())
                && current.release().equals(release)) {
            releases.remove(release.userId());
            completed.put(release.userId(), release.lookupHash());
            return true;
        }
        return false;
    }

    @Override
    public synchronized boolean releaseCompleted(long userId) {
        return completed.containsKey(userId);
    }

    @Override
    public synchronized boolean releaseConfirmed(MobileRelease release) {
        return release.lookupHash().equals(completed.get(release.userId()));
    }

    @Override
    public synchronized void scheduleErasedRelease(UserAccount tombstone, String lookupHash, boolean missing) {
        if (missing) {
            if (byId.containsKey(tombstone.userId())) {
                throw new BusinessException(ErrorCode.CONFLICT, "profile appeared during erasure; retry");
            }
            store(tombstone);
        }
        if (!releaseConfirmed(new MobileRelease(tombstone.userId(), lookupHash))) {
            completed.remove(tombstone.userId());
            releases.putIfAbsent(tombstone.userId(),
                    new Pending(new MobileRelease(tombstone.userId(), lookupHash), Instant.now(), null));
        }
    }

    private record Pending(MobileRelease release, Instant due, java.util.UUID token) {
    }

    @Override
    public Optional<UserAccount> findById(long userId) {
        return Optional.ofNullable(byId.get(userId));
    }

    @Override
    public Optional<UserAccount> findByMobile(String mobile) {
        Long userId = idByMobile.get(mobile);
        return userId == null ? Optional.empty() : findById(userId);
    }
}
