package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.crypto.AesGcmFieldEncryptor;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.user.service.MobileReleaseJob;
import com.emall.user.service.UserService;
import java.time.Clock;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class MobileReleaseContract {
    static void exercise(DataSource db) throws Exception {
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        var routes = spy(ShardRouteIndex.local());
        var repository = repository(db);
        var routing = ShardRoutingOperations.noop();
        var service = new UserService(repository, new SnowflakeIdGenerator(1), routing, OwnershipGuard.noop(), routes);
        String mobile = "15500007901";
        String binding = ShardRouteIndex.lookupHash("identity-binding-v1:" + mobile);
        int old = 7901;
        String other = "15500007904";
        routes.bindUnique("user-mobile", other, old);
        var user = tx.execute(status -> service.register(old, mobile, "original"));
        tx.executeWithoutResult(status -> {
            service.prepareDeletionAcknowledgement(old, mobile, binding);
            status.setRollbackOnly();
        });
        assertThat(repository.dueReleases(1)).isEmpty();
        assertThat(repository.findById(old).orElseThrow().mobile()).isEqualTo(mobile);
        tx.executeWithoutResult(status -> service.prepareDeletionAcknowledgement(old, mobile, binding));
        var restarted = repository(db);
        String hash = ShardRouteIndex.lookupHash(mobile);
        assertThat(restarted.dueReleases(1)).containsExactly(new UserRepository.MobileRelease(old, hash));
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(old);
        assertThatThrownBy(() -> restarted.create(user)).isInstanceOf(BusinessException.class);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("lost directory acknowledgement");
        }).doCallRealMethod().when(routes).releaseErasedMobile(hash, old);
        try (var coordinator = new PartitionedShardWorkCoordinator(routing,
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "restarted"))) {
            var job = new MobileReleaseJob(restarted, routes, coordinator, BusinessMetrics.noop());
            job.recover();
            assertThat(routes.authoritativeOwner("user-mobile", mobile)).isEmpty();
            boolean premature = tx.execute(status -> service.prepareDeletionAcknowledgement(old, mobile, binding));
            assertThat(premature).isFalse();
            tx.executeWithoutResult(status -> service.register(old + 1L, mobile, "replacement"));
            var sql = new JdbcTemplate(db);
            assertThat(sql.update(
                    "UPDATE user_account SET release_due_at=CURRENT_TIMESTAMP(6) "
                            + "WHERE user_id=? AND release_lookup_hash=? AND release_due_at>CURRENT_TIMESTAMP(6)",
                    old, hash)).isOne();
            job.recover();
            assertThat(sql.queryForObject("SELECT COUNT(*) FROM user_account WHERE user_id=? "
                    + "AND release_lookup_hash IS NULL AND release_due_at IS NULL", Integer.class, old)).isOne();
            assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(old + 1L);
            boolean ready = tx.execute(status -> service.prepareDeletionAcknowledgement(old, mobile, binding));
            assertThat(ready).isTrue();
            assertThat(sql.queryForObject("SELECT release_proof FROM user_account WHERE user_id=?", String.class, old))
                    .isNotBlank().isNotEqualTo(hash).doesNotContain(mobile);
            // A pre-upgrade completion bit names no route. Recheck the actual directory
            // without touching its new owner.
            assertThat(sql.update("UPDATE user_account SET release_proof=NULL WHERE user_id=?", old)).isOne();
            boolean legacy = tx.execute(status -> service.prepareDeletionAcknowledgement(old, mobile, binding));
            assertThat(legacy).isFalse();
            job.recover();
            assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(old + 1L);
            assertThat(restarted.releaseConfirmed(new UserRepository.MobileRelease(old, hash))).isTrue();
            String oldReceipt = new AesGcmFieldEncryptor("test-only-encryption-key")
                    .lookupHash("user-mobile-release:v1:" + old + ":" + hash);
            sql.update("UPDATE user_account SET release_proof=? WHERE user_id=?", oldReceipt, old);
            boolean unfenced = tx.execute(status -> service.prepareDeletionAcknowledgement(old, mobile, binding));
            assertThat(unfenced).isFalse();
            job.recover();
            assertThat(restarted.releaseConfirmed(new UserRepository.MobileRelease(old, hash))).isTrue();
            String otherBinding = ShardRouteIndex.lookupHash("identity-binding-v1:" + other);
            assertThatThrownBy(() -> routes.bindUnique("user-mobile", "15500007905", old))
                    .isInstanceOf(BusinessException.class);
            boolean unrelated = tx.execute(status -> service.prepareDeletionAcknowledgement(old, other, otherBinding));
            assertThat(unrelated).isFalse();
            assertThat(routes.authoritativeOwner("user-mobile", other)).hasValue(old);
            var item = restarted.dueReleases(1).get(0);
            var lost = restarted.claimRelease(item).orElseThrow();
            assertThat(repository.claimRelease(item)).isEmpty();
            assertThat(sql.update("UPDATE user_account SET release_due_at=CURRENT_TIMESTAMP(6) WHERE user_id=?", old))
                    .isOne();
            assertThat(restarted.completeRelease(lost)).isFalse();
            var takeover = repository.claimRelease(item).orElseThrow();
            assertThat(restarted.completeRelease(lost)).isFalse();
            assertThat(restarted.releaseCompleted(old)).isFalse();
            routes.releaseErasedMobile(item.lookupHash(), item.userId());
            assertThat(repository.completeRelease(takeover)).isTrue();
            assertThat(routes.authoritativeOwner("user-mobile", other)).isEmpty();
            assertThat(restarted.releaseConfirmed(new UserRepository.MobileRelease(old, hash))).isFalse();
            boolean corrected = tx.execute(status -> service.prepareDeletionAcknowledgement(old, other, otherBinding));
            assertThat(corrected).isTrue();

            int missing = 7903;
            String unprojected = "15500007903";
            String missingBinding = ShardRouteIndex.lookupHash("identity-binding-v1:" + unprojected);
            routes.bindUnique("user-mobile", unprojected, missing);
            boolean accepted =
                    tx.execute(status -> service.prepareDeletionAcknowledgement(missing, unprojected, missingBinding));
            assertThat(accepted).isFalse();
            assertThat(repository.findById(missing).orElseThrow().mobile()).isEqualTo("deleted-" + missing);
            job.recover();
            assertThat(restarted.releaseCompleted(missing)).isTrue();
            assertThat(routes.authoritativeOwner("user-mobile", unprojected)).isEmpty();
        }
    }

    static UserRepository repository(DataSource db) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(UserAccountMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(UserAccountMapper.class);
        return new MybatisPlusUserRepository(mapper, new AesGcmFieldEncryptor("test-only-encryption-key"));
    }
}
