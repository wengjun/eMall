package com.emall.user.repository;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.emall.common.crypto.FieldEncryptor;
import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import java.time.LocalDateTime;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import java.util.List;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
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
    public UserAccount erase(UserAccount original, String lookupHash) {
        var erased = original.erasePersonalData();
        var update = profileUpdate(toEntity(erased))
                .and(identity -> identity.eq("mobile_hash", fieldEncryptor.lookupHash(original.mobile())).or()
                        .eq("mobile", original.mobile()))
                .set("release_lookup_hash", lookupHash).set("release_proof", null).set("release_claim_token", null)
                .set("release_completed", false).setSql("release_due_at = CURRENT_TIMESTAMP(6)");
        if (userAccountMapper.update(null, update) != 1) {
            throw new BusinessException(ErrorCode.CONFLICT, "profile changed during erasure; retry");
        }
        return erased;
    }

    private UpdateWrapper<UserAccountEntity> profileUpdate(UserAccountEntity entity) {
        return new UpdateWrapper<UserAccountEntity>().eq("user_id", entity.getUserId())
                .set("mobile", entity.getMobile()).set("mobile_ciphertext", entity.getMobileCiphertext())
                .set("mobile_hash", entity.getMobileHash()).set("nickname", entity.getNickname())
                .set("status", entity.getStatus()).set("updated_at", entity.getUpdatedAt());
    }

    @Override
    public List<MobileRelease> dueReleases(int limit) {
        return userAccountMapper
                .selectList(new QueryWrapper<UserAccountEntity>().select("user_id", "release_lookup_hash")
                        .apply("release_due_at <= CURRENT_TIMESTAMP(6)").orderByAsc("release_due_at", "user_id")
                        .last("LIMIT " + Math.min(100, Math.max(1, limit))))
                .stream().map(entity -> new MobileRelease(entity.getUserId(), entity.getReleaseLookupHash())).toList();
    }

    @Override
    public Optional<ReleaseClaim> claimRelease(MobileRelease release) {
        var claim = new ReleaseClaim(release, java.util.UUID.randomUUID());
        int changed = userAccountMapper.update(null,
                pending(release).apply("release_due_at <= CURRENT_TIMESTAMP(6)")
                        .set("release_claim_token", claim.token().toString())
                        .setSql("release_due_at = TIMESTAMPADD(SECOND, 60, CURRENT_TIMESTAMP(6))"));
        return changed == 1 ? Optional.of(claim) : Optional.empty();
    }

    @Override
    public boolean completeRelease(ReleaseClaim claim) {
        return userAccountMapper.update(null,
                pending(claim.release()).eq("release_claim_token", claim.token().toString())
                        .apply("release_due_at > CURRENT_TIMESTAMP(6)").set("release_lookup_hash", null)
                        .set("release_due_at", null).set("release_claim_token", null).set("release_completed", true)
                        .set("release_proof", receipt(claim.release()))) == 1;
    }

    @Override
    public boolean releaseCompleted(long userId) {
        return userAccountMapper.exists(new QueryWrapper<UserAccountEntity>().eq("user_id", userId)
                .eq("status", UserStatus.CLOSED.name()).eq("release_completed", true).isNotNull("release_proof"));
    }

    @Override
    public boolean releaseConfirmed(MobileRelease release) {
        return userAccountMapper.exists(new QueryWrapper<UserAccountEntity>().eq("user_id", release.userId())
                .eq("status", UserStatus.CLOSED.name()).eq("release_completed", true)
                .eq("release_proof", receipt(release)));
    }

    private String receipt(MobileRelease release) {
        return fieldEncryptor.lookupHash("user-mobile-revocation:v2:" + release.userId() + ":" + release.lookupHash());
    }

    @Override
    public void scheduleErasedRelease(UserAccount tombstone, String lookupHash, boolean missing) {
        if (missing) {
            userAccountMapper.insert(toEntity(tombstone));
        }
        userAccountMapper.update(null,
                new UpdateWrapper<UserAccountEntity>().eq("user_id", tombstone.userId())
                        .eq("status", UserStatus.CLOSED.name()).isNull("release_lookup_hash")
                        .and(done -> done.eq("release_completed", false).or().isNull("release_proof").or()
                                .ne("release_proof", receipt(new MobileRelease(tombstone.userId(), lookupHash))))
                        .set("release_completed", false).set("release_proof", null).set("release_claim_token", null)
                        .set("release_lookup_hash", lookupHash).setSql("release_due_at = CURRENT_TIMESTAMP(6)"));
    }

    private UpdateWrapper<UserAccountEntity> pending(MobileRelease release) {
        return new UpdateWrapper<UserAccountEntity>().eq("user_id", release.userId())
                .eq("status", UserStatus.CLOSED.name()).eq("release_lookup_hash", release.lookupHash());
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
