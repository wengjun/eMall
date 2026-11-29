package com.emall.user.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import com.emall.user.repository.InMemoryUserRepository;
import org.junit.jupiter.api.Test;

class UserServiceTest {
    private final UserService userService = new UserService(new InMemoryUserRepository(), new SnowflakeIdGenerator(1));

    @Test
    void shouldRegisterAndRenameUser() {
        UserAccount created = userService.register("13800000000", "alice");
        UserAccount renamed = userService.rename(created.userId(), "alice-new");

        assertThat(created.mobile()).isEqualTo("13800000000");
        assertThat(created.nickname()).isEqualTo("alice");
        assertThat(created.status()).isEqualTo(UserStatus.NORMAL);
        assertThat(renamed.nickname()).isEqualTo("alice-new");
        assertThat(renamed.updatedAt()).isAfterOrEqualTo(created.updatedAt());
    }

    @Test
    void shouldRejectDuplicateMobile() {
        userService.register("13800000001", "alice");

        assertThatThrownBy(() -> userService.register("13800000001", "bob")).isInstanceOf(BusinessException.class)
                .hasMessageContaining("mobile already registered");
    }

    @Test
    void failedProfileReadCannotReleaseAnExistingMobileBinding() {
        var routes = ShardRouteIndex.local();
        var repository = spy(new InMemoryUserRepository());
        var service = new UserService(repository, new SnowflakeIdGenerator(1), ShardRoutingOperations.noop(),
                OwnershipGuard.noop(), routes);
        String mobile = "13800000005";
        var original = service.register(501L, mobile, "alice");
        doThrow(new IllegalStateException("profile unavailable")).doCallRealMethod().when(repository).findById(501L);

        assertThatThrownBy(() -> service.register(501L, mobile, "alice")).hasMessage("profile unavailable");
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(501L);
        assertThatThrownBy(() -> service.register(502L, mobile, "bob")).isInstanceOf(BusinessException.class)
                .hasMessage("mobile already registered");
        assertThat(service.register(501L, mobile, "alice")).isEqualTo(original);
    }

    @Test
    void shouldRejectMissingUser() {
        assertThatThrownBy(() -> userService.get(404L)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("user not found");
    }

    @Test
    void shouldRejectChangingClosedUser() {
        UserAccount created = userService.register("13800000002", "alice");

        UserAccount closed = userService.changeStatus(created.userId(), UserStatus.CLOSED);

        assertThat(closed.status()).isEqualTo(UserStatus.CLOSED);
        assertThatThrownBy(() -> userService.changeStatus(created.userId(), UserStatus.NORMAL))
                .isInstanceOf(BusinessException.class).hasMessageContaining("closed profile cannot be changed");
    }

    @Test
    void shouldApplyPrivacyDeleteAndAllowMobileReuse() {
        var repository = new InMemoryUserRepository();
        var index = ShardRouteIndex.local();
        var routing = ShardRoutingOperations.noop();
        var service = new UserService(repository, new SnowflakeIdGenerator(1), routing, OwnershipGuard.noop(), index);
        UserAccount created = service.register("13800000003", "alice");
        service.changeStatus(created.userId(), UserStatus.CLOSED);
        UserAccount erased = service.applyPrivacyRequest(created.userId(), "delete");
        assertThatThrownBy(() -> service.register("13800000003", "bob")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> service.confirmErasedFromIdentity(created.userId()))
                .hasMessageContaining("lacks a confirmed profile erasure");
        assertThatThrownBy(() -> repository.create(created)).isInstanceOf(BusinessException.class);
        try (var coordinator = new com.emall.common.task.PartitionedShardWorkCoordinator(routing,
                new com.emall.common.task.InMemoryDistributedTaskLock(java.time.Clock.systemUTC(), "test"))) {
            new MobileReleaseJob(repository, index, coordinator, com.emall.common.metrics.BusinessMetrics.noop())
                    .recover();
        }
        assertThat(service.confirmErasedFromIdentity(created.userId())).isEqualTo(UserStatus.CLOSED);
        UserAccount reused = service.register("13800000003", "bob");

        assertThat(erased.status()).isEqualTo(UserStatus.CLOSED);
        assertThat(erased.mobile()).startsWith("deleted-");
        assertThat(erased.nickname()).startsWith("deleted-user-");
        assertThat(reused.nickname()).isEqualTo("bob");
    }

    @Test
    void shouldApplyPrivacyFreezeAndReturnMaskedSnapshot() {
        UserAccount created = userService.register("13800000004", "alice");

        UserAccount frozen = userService.applyPrivacyRequest(created.userId(), "freeze");
        UserAccount snapshot = userService.privacySnapshot(created.userId());

        assertThat(frozen.status()).isEqualTo(UserStatus.FROZEN);
        assertThat(snapshot.mobile()).isEqualTo("138****0004");
    }
}
