package com.emall.user.repository;

import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import java.util.Optional;
import java.util.List;

public interface UserRepository {
    UserAccount create(UserAccount user);

    UserAccount rename(long userId, String nickname);

    UserAccount changeStatus(long userId, UserStatus status);

    Optional<UserAccount> findById(long userId);

    Optional<UserAccount> findByMobile(String mobile);

    UserAccount erase(UserAccount original, String lookupHash);

    List<MobileRelease> dueReleases(int limit);

    Optional<ReleaseClaim> claimRelease(MobileRelease release);

    boolean completeRelease(ReleaseClaim claim);

    boolean releaseCompleted(long userId);

    boolean releaseConfirmed(MobileRelease release);

    void scheduleErasedRelease(UserAccount tombstone, String lookupHash, boolean missing);

    record MobileRelease(long userId, String lookupHash) {
    }

    record ReleaseClaim(MobileRelease release, java.util.UUID token) {
    }
}
