package com.emall.user.repository;

import com.emall.user.domain.UserAccount;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.user.domain.UserStatus;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
public class InMemoryUserRepository implements UserRepository {
    private final ConcurrentMap<Long, UserAccount> byId = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Long> idByMobile = new ConcurrentHashMap<>();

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
    public UserAccount save(UserAccount user) {
        UserAccount previous = byId.put(user.userId(), user);
        if (previous != null && !previous.mobile().equals(user.mobile())) {
            idByMobile.remove(previous.mobile(), user.userId());
        }
        idByMobile.put(user.mobile(), user.userId());
        return user;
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
