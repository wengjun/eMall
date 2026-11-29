package com.emall.user.repository;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.crypto.FieldEncryptor;
import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.Instant;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import java.util.Optional;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Repository;

@Repository
@ConditionalOnProperty(name = "emall.storage", havingValue = "jdbc", matchIfMissing = true)
public class MybatisPlusUserRepository implements UserRepository {
    private final UserAccountMapper userAccountMapper;
    private final FieldEncryptor fieldEncryptor;

    public MybatisPlusUserRepository(UserAccountMapper userAccountMapper, FieldEncryptor fieldEncryptor) {
        this.userAccountMapper = userAccountMapper;
        this.fieldEncryptor = fieldEncryptor;
    }

    @Override
    public UserAccount create(UserAccount user) {
        try {
            userAccountMapper.insert(toEntity(user));
        } catch (DuplicateKeyException ex) {
            // A duplicate insert may have waited for a concurrent commit after our first
            // snapshot.
            return locked(user.userId())
                    .filter(current -> current.status() != UserStatus.CLOSED && current.mobile().equals(user.mobile()))
                    .orElseThrow(
                            () -> new BusinessException(ErrorCode.CONFLICT, "conflicting profile identity or mobile"));
        }
        return user;
    }

    @Override
    public UserAccount rename(long userId, String nickname) {
        return patch(userId, new UpdateWrapper<UserAccountEntity>().set("nickname", nickname));
    }

    @Override
    public UserAccount changeStatus(long userId, UserStatus status) {
        return patch(userId, new UpdateWrapper<UserAccountEntity>().set("status", status.name()));
    }

    private UserAccount patch(long userId, UpdateWrapper<UserAccountEntity> fields) {
        if (userAccountMapper.update(null, fields.eq("user_id", userId).ne("status", UserStatus.CLOSED.name())
                .set("updated_at", LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC))) == 0) {
            var current = locked(userId);
            if (current.isEmpty()) {
                throw new BusinessException(ErrorCode.NOT_FOUND, "user not found");
            }
            if (current.get().status() == UserStatus.CLOSED) {
                throw new BusinessException(ErrorCode.CONFLICT, "closed profile cannot be changed");
            }
            return current.get();
        }
        return locked(userId).orElseThrow();
    }

    private Optional<UserAccount> locked(long userId) {
        return Optional
                .ofNullable(userAccountMapper
                        .selectOne(new QueryWrapper<UserAccountEntity>().eq("user_id", userId).last("FOR UPDATE")))
                .map(this::toDomain);
    }

    @Override
    public UserAccount save(UserAccount user) {
        UserAccountEntity entity = toEntity(user);
        try {
            userAccountMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            userAccountMapper.update(null, new UpdateWrapper<UserAccountEntity>().set("mobile", entity.getMobile())
                    .set("mobile_ciphertext", entity.getMobileCiphertext()).set("mobile_hash", entity.getMobileHash())
                    .set("nickname", entity.getNickname()).set("status", entity.getStatus())
                    .set("updated_at", entity.getUpdatedAt()).eq("user_id", entity.getUserId()));
        }
        return user;
    }

    @Override
    public Optional<UserAccount> findById(long userId) {
        return Optional.ofNullable(userAccountMapper.selectById(userId)).map(this::toDomain);
    }

    @Override
    public Optional<UserAccount> findByMobile(String mobile) {
        String mobileHash = fieldEncryptor.lookupHash(mobile);
        return Optional
                .ofNullable(userAccountMapper.selectOne(
                        new QueryWrapper<UserAccountEntity>().eq("mobile_hash", mobileHash).or().eq("mobile", mobile)))
                .map(this::toDomain);
    }

    private UserAccountEntity toEntity(UserAccount user) {
        String mobileHash = fieldEncryptor.lookupHash(user.mobile());
        UserAccountEntity entity = new UserAccountEntity();
        entity.setUserId(user.userId());
        entity.setMobile(mobileHash);
        entity.setMobileCiphertext(fieldEncryptor.encrypt(user.mobile()));
        entity.setMobileHash(mobileHash);
        entity.setNickname(user.nickname());
        entity.setStatus(user.status().name());
        entity.setCreatedAt(LocalDateTime.ofInstant(user.createdAt(), ZoneOffset.UTC));
        entity.setUpdatedAt(LocalDateTime.ofInstant(user.updatedAt(), ZoneOffset.UTC));
        return entity;
    }

    private UserAccount toDomain(UserAccountEntity entity) {
        String encryptedMobile = entity.getMobileCiphertext();
        String mobile = encryptedMobile == null || encryptedMobile.isBlank()
                ? entity.getMobile()
                : fieldEncryptor.decrypt(encryptedMobile);
        return new UserAccount(entity.getUserId(), mobile, entity.getNickname(), UserStatus.valueOf(entity.getStatus()),
                entity.getCreatedAt().toInstant(ZoneOffset.UTC), entity.getUpdatedAt().toInstant(ZoneOffset.UTC));
    }
}
