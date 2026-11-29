package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.crypto.AesGcmFieldEncryptor;
import com.emall.common.event.AccountLifecycleEventPayload;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.MybatisPlusAggregateVersionGuard;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.user.messaging.IdentityAccountEventConsumer;
import com.emall.user.service.MobileReleaseJob;
import com.emall.user.service.UserLifecycleProjectionService;
import com.emall.user.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import javax.sql.DataSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

final class DeletionReceiptContract {
    static void exercise(DataSource db) throws Exception {
        int id = 7941;
        String mobile = "15500007941";
        var payload = new AccountLifecycleEventPayload(id, mobile, "example",
                ShardRouteIndex.lookupHash("identity-binding-v1:" + mobile), "DELETION_PENDING", "test");
        var json = new ObjectMapper().findAndRegisterModules();
        var cfg = new MybatisConfiguration();
        cfg.addMapper(UserAccountMapper.class);
        cfg.addMapper(ProcessedMessageRecordMapper.class);
        cfg.addMapper(AggregateVersionRecordMapper.class);
        cfg.addMapper(UserOutboxEventMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(cfg);
        factory.setDataSource(db);
        var session = new SqlSessionTemplate(factory.getObject());
        var users = new MybatisPlusUserRepository(session.getMapper(UserAccountMapper.class),
                new AesGcmFieldEncryptor("test-only-encryption-key"));
        var routes = ShardRouteIndex.local();
        var routing = ShardRoutingOperations.noop();
        routes.bindUnique("user-mobile", mobile, id);
        var ids = new SnowflakeIdGenerator(7);
        var service = new UserService(users, ids, routing, OwnershipGuard.noop(), routes);
        var outbox = spy(new MybatisPlusUserOutboxRepository(session.getMapper(UserOutboxEventMapper.class), json));
        var projection = new UserLifecycleProjectionService(service, outbox, ids);
        var inbox = new MybatisPlusProcessedMessageRepositorySupport(
                session.getMapper(ProcessedMessageRecordMapper.class)) {
        };
        var consumer = new IdentityAccountEventConsumer(json, projection, BusinessMetrics.noop(), inbox, 4,
                new DataSourceTransactionManager(db),
                new MybatisPlusAggregateVersionGuard(session.getMapper(AggregateVersionRecordMapper.class)), routing);
        var sql = new JdbcTemplate(db);
        var tx = new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(db));
        long unrelated = id + 1L;
        String otherMobile = "15500007942";
        tx.executeWithoutResult(status -> service.register(unrelated, otherMobile, "unrelated"));
        var unrelatedDeletion = new AccountLifecycleEventPayload(unrelated, otherMobile, "unrelated",
                ShardRouteIndex.lookupHash("identity-binding-v1:" + otherMobile), "DELETION_PENDING", "test");
        String misaddressed = json.writeValueAsString(OutboxEvent
                .create("wrong-account-7941", "IdentityAccount", Integer.toString(id),
                        EventTypes.ACCOUNT_DELETION_REQUESTED, "identity", "1.0.0", unrelatedDeletion)
                .withAggregateVersion(1));
        assertThatThrownBy(() -> consumer.onIdentityEvent(misaddressed))
                .hasMessageContaining("versioned profile account");
        assertThat(users.findById(unrelated).orElseThrow().mobile()).isEqualTo(otherMobile);
        assertThat(users.dueReleases(10)).isEmpty();
        assertThat(ackCount(sql, unrelated)).isZero();
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM consumed_aggregate_version WHERE aggregate_id=?",
                Integer.class, Integer.toString(id))).isZero();
        String pending = message(json, payload, EventTypes.ACCOUNT_DELETION_REQUESTED, 1);
        var padded = new AccountLifecycleEventPayload(id, mobile + " ", "example", payload.bindingHash(),
                "DELETION_PENDING", "test");
        var alternateKey =
                json.writeValueAsString(OutboxEvent
                        .create("wrong-route-7941", "IdentityAccount", Integer.toString(id),
                                EventTypes.ACCOUNT_DELETION_REQUESTED, "identity", "1.0.0", padded)
                        .withAggregateVersion(1));
        assertThatThrownBy(() -> consumer.onIdentityEvent(alternateKey))
                .hasMessageContaining("original identity binding");
        assertThat(users.findById(id)).isEmpty();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(id);
        consumer.onIdentityEvent(pending);
        consumer.onIdentityEvent(pending);
        consumer.onIdentityEvent(message(json, payload, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED, 2));
        assertThat(ackCount(sql, id)).isZero();
        assertThat(routes.authoritativeOwner("user-mobile", mobile)).hasValue(id);
        try (var coordinator = new PartitionedShardWorkCoordinator(routing,
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "receipt"))) {
            new MobileReleaseJob(users, routes, coordinator, BusinessMetrics.noop()).recover();
        }
        assertThat(users.releaseCompleted(id)).isTrue();
        String ready = message(json, payload, EventTypes.ACCOUNT_RECONCILIATION_REQUESTED, 3);
        doAnswer(call -> {
            call.callRealMethod();
            throw new IllegalStateException("failed before receipt commit");
        }).doCallRealMethod().when(outbox).save(any());
        assertThatThrownBy(() -> consumer.onIdentityEvent(ready)).hasMessage("failed before receipt commit");
        assertThat(ackCount(sql, id)).isZero();
        consumer.onIdentityEvent(ready);
        consumer.onIdentityEvent(ready);
        assertThat(ackCount(sql, id)).isOne();
        assertThat(sql.queryForObject("SELECT status FROM processed_message WHERE message_id='erase-7941-3'",
                String.class)).isEqualTo("PROCESSED");
    }

    private static int ackCount(JdbcTemplate sql, long id) {
        return sql.queryForObject("SELECT COUNT(*) FROM outbox_event WHERE aggregate_id=? AND event_type=?",
                Integer.class, Long.toString(id), EventTypes.USER_PROFILE_DELETION_COMPLETED);
    }

    private static String message(ObjectMapper json, AccountLifecycleEventPayload payload, String type, int version)
            throws Exception {
        return json.writeValueAsString(OutboxEvent
                .create("erase-" + payload.accountId() + "-" + version, "IdentityAccount",
                        Long.toString(payload.accountId()), type, "identity", "1.0.0", payload)
                .withAggregateVersion(version));
    }
}
