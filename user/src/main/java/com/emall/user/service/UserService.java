package com.emall.user.service;

import com.emall.common.api.ErrorCode;
import com.emall.common.event.IdentityProfileBinding;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import com.emall.user.repository.UserRepository;
import java.time.Instant;
import java.util.Locale;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class UserService {
    private final UserRepository userRepository;
    private final SnowflakeIdGenerator idGenerator;
    private final ShardRoutingOperations shardRoutingOperations;
    private final OwnershipGuard ownershipGuard;
    private final ShardRouteIndex shardRouteIndex;

    public UserService(UserRepository userRepository, SnowflakeIdGenerator idGenerator) {
        this(userRepository, idGenerator, ShardRoutingOperations.noop(), OwnershipGuard.noop(),
                ShardRouteIndex.local());
    }

    @Autowired
    public UserService(UserRepository userRepository, SnowflakeIdGenerator idGenerator,
            ShardRoutingOperations shardRoutingOperations, OwnershipGuard ownershipGuard,
            ShardRouteIndex shardRouteIndex) {
        this.userRepository = userRepository;
        this.idGenerator = idGenerator;
        this.shardRoutingOperations = shardRoutingOperations;
        this.ownershipGuard = ownershipGuard;
        this.shardRouteIndex = shardRouteIndex;
    }

    @Transactional
    public UserAccount register(String mobile, String nickname) {
        return register(idGenerator.nextId(), mobile, nickname);
    }

    @Transactional
    public UserAccount register(long userId, String mobile, String nickname) {
        if (!IdentityProfileBinding.isCanonical(mobile)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "a canonical customer mobile number is required");
        }
        try {
            shardRouteIndex.bindUniqueTransactional("user-mobile", mobile, userId);
        } catch (BusinessException ex) {
            if (ex.errorCode() == ErrorCode.CONFLICT) {
                throw new BusinessException(ErrorCode.CONFLICT, "mobile already registered");
            }
            throw ex;
        }
        // Only the transaction's versioned reservation may compensate a failed
        // registration.
        return registerInShard(userId, mobile, nickname);
    }

    private UserAccount registerInShard(long userId, String mobile, String nickname) {
        return shardRoutingOperations.execute("user_account", userId, () -> {
            UserAccount sameIdentity = userRepository.findById(userId).orElse(null);
            if (sameIdentity != null) {
                verifyBinding(sameIdentity, IdentityProfileBinding.hash(mobile));
                return sameIdentity;
            }
            userRepository.findByMobile(mobile).ifPresent(existing -> {
                if (existing.userId() == userId) {
                    return;
                }
                throw new BusinessException(ErrorCode.CONFLICT, "mobile already registered");
            });
            Instant now = Instant.now();
            ownershipGuard.checkWrite("user", userId);
            UserAccount user = new UserAccount(userId, mobile, nickname, UserStatus.NORMAL, now, now);
            return userRepository.create(user);
        });
    }

    @Transactional
    public UserAccount provisionFromIdentity(long accountId, String mobile, String nickname, String expectedBinding) {
        requireSubjectBinding(mobile, expectedBinding);
        UserAccount user = register(accountId, mobile, nickname);
        if (user.status() == UserStatus.FROZEN) {
            return projectStatusFromIdentity(accountId, expectedBinding, UserStatus.NORMAL);
        }
        return user;
    }

    @Transactional
    public UserAccount restrictFromIdentity(long accountId, String mobile, String nickname, String expectedBinding,
            UserStatus status) {
        if (status != UserStatus.CLOSED && status != UserStatus.FROZEN) {
            throw new IllegalArgumentException("a restrictive profile status is required");
        }
        requireSubjectBinding(mobile, expectedBinding);
        return shardRoutingOperations.execute("user_account", accountId, () -> {
            // A restriction can be the first delivered event. Only missing profiles need
            // provisioning.
            var user = userRepository.findById(accountId).orElseGet(() -> register(accountId, mobile, nickname));
            return projectStatus(user, expectedBinding, status);
        });
    }

    private void requireSubjectBinding(String mobile, String expectedBinding) {
        if (!IdentityProfileBinding.matches(mobile, expectedBinding)) {
            throw new BusinessException(ErrorCode.CONFLICT, "identity binding hash does not match profile subject");
        }
    }

    @Transactional
    public UserAccount projectStatusFromIdentity(long accountId, String expectedBinding, UserStatus status) {
        return shardRoutingOperations.execute("user_account", accountId, () -> {
            UserAccount user = userRepository.findById(accountId)
                    .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "identity profile not found"));
            return projectStatus(user, expectedBinding, status);
        });
    }

    private UserAccount projectStatus(UserAccount user, String expectedBinding, UserStatus status) {
        verifyBinding(user, expectedBinding);
        if (user.status() == UserStatus.CLOSED && status != UserStatus.CLOSED) {
            throw new BusinessException(ErrorCode.CONFLICT, "closed profile cannot be restored");
        }
        if (user.status() == status) {
            return user;
        }
        ownershipGuard.checkWrite("user", user.userId());
        return userRepository.changeStatus(user.userId(), status);
    }

    public UserStatus confirmErasedFromIdentity(long accountId) {
        return shardRoutingOperations.execute("user_account", accountId, () -> {
            var current = userRepository.findById(accountId);
            if (current.filter(this::erased).isEmpty() || !userRepository.releaseCompleted(accountId)) {
                throw new BusinessException(ErrorCode.CONFLICT, "deleted identity lacks a confirmed profile erasure");
            }
            return UserStatus.CLOSED;
        });
    }

    @Transactional
    public boolean prepareDeletionAcknowledgement(long accountId, String subject, String expectedBinding) {
        if (!IdentityProfileBinding.matches(subject, expectedBinding)) {
            throw new BusinessException(ErrorCode.CONFLICT, "deletion requires the original identity binding");
        }
        return shardRoutingOperations.execute("user_account", accountId, () -> {
            var current = userRepository.findById(accountId).orElse(null);
            String lookupHash = ShardRouteIndex.lookupHash(subject);
            if (current != null && erased(current)
                    && userRepository.releaseConfirmed(new UserRepository.MobileRelease(accountId, lookupHash))) {
                return true;
            }
            ownershipGuard.checkWrite("user", accountId);
            if (current != null && !erased(current)) {
                verifyBinding(current, expectedBinding);
                userRepository.erase(current, ShardRouteIndex.lookupHash(current.mobile()));
            } else {
                Instant now = Instant.now();
                var tombstone = current == null
                        ? new UserAccount(accountId, "", "", UserStatus.CLOSED, now, now).erasePersonalData()
                        : current;
                userRepository.scheduleErasedRelease(tombstone, lookupHash, current == null);
            }
            return false;
        });
    }

    public UserAccount get(long userId) {
        return shardRoutingOperations.executeRead("user_account", userId, () -> userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "user not found")));
    }

    @Transactional
    public UserAccount rename(long userId, String nickname) {
        return shardRoutingOperations.execute("user_account", userId, () -> {
            ownershipGuard.checkWrite("user", userId);
            return userRepository.rename(userId, nickname);
        });
    }

    @Transactional
    public UserAccount changeStatus(long userId, UserStatus status) {
        return shardRoutingOperations.execute("user_account", userId, () -> {
            ownershipGuard.checkWrite("user", userId);
            return userRepository.changeStatus(userId, status);
        });
    }

    @Transactional
    public UserAccount applyPrivacyRequest(long userId, String requestType) {
        return shardRoutingOperations.execute("user_account", userId, () -> {
            ownershipGuard.checkWrite("user", userId);
            String normalizedType = normalizeRequestType(requestType);
            if ("freeze".equals(normalizedType)) {
                return userRepository.changeStatus(userId, UserStatus.FROZEN);
            }
            if ("delete".equals(normalizedType) || "erase".equals(normalizedType)) {
                UserAccount user = userRepository.findById(userId)
                        .orElseThrow(() -> new BusinessException(ErrorCode.NOT_FOUND, "user not found"));
                if (erased(user)) {
                    return user;
                }
                return userRepository.erase(user, ShardRouteIndex.lookupHash(user.mobile()));
            }
            throw new BusinessException(ErrorCode.BAD_REQUEST, "unsupported privacy request type");
        });
    }

    public UserAccount privacySnapshot(long userId) {
        return get(userId).maskSensitive();
    }

    private boolean erased(UserAccount user) {
        return user.status() == UserStatus.CLOSED && user.mobile().equals("deleted-" + user.userId());
    }

    private String normalizeRequestType(String requestType) {
        String normalized = requestType == null ? "" : requestType.trim().toLowerCase(Locale.ROOT);
        if (normalized.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "privacy request type must not be blank");
        }
        return normalized;
    }

    private void verifyBinding(UserAccount user, String expectedBinding) {
        if (!IdentityProfileBinding.matches(user.mobile(), expectedBinding)) {
            throw new BusinessException(ErrorCode.CONFLICT, "identity and profile bindings do not match");
        }
    }

}
