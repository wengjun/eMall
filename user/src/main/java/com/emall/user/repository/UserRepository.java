package com.emall.user.repository;

import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import java.util.Optional;

public interface UserRepository {
    UserAccount create(UserAccount user);

    UserAccount rename(long userId, String nickname);

    UserAccount changeStatus(long userId, UserStatus status);

    UserAccount save(UserAccount user);

    Optional<UserAccount> findById(long userId);

    Optional<UserAccount> findByMobile(String mobile);
}
