package com.emall.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.UserProfileLifecycleEventPayload;
import com.emall.common.outbox.OutboxEventRecord;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"emall.storage=jdbc", "spring.flyway.enabled=true",
        "spring.kafka.listener.auto-startup=false", "spring.task.scheduling.enabled=false",
        "emall.events.outbox-publish-delay=1h", "emall.identity.lifecycle.reconciliation-delay=1h"})
class AccountLifecycleRepositoryIT {
    private static final String PASSWORD = "StrongPassword123";
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Autowired
    private AccountLifecycleService lifecycleService;

    @Autowired
    private IdentityAccountMapper accountMapper;

    @Autowired
    private IdentityCredentialMapper credentialMapper;

    @Autowired
    private IdentityLifecycleMapper lifecycleMapper;

    @Autowired
    private IdentityOutboxEventMapper outboxMapper;

    @Autowired
    private UserProfileEventConsumer consumer;

    @Autowired
    private ObjectMapper json;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        registry.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        registry.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
    }

    @Test
    void concurrentRegistrationRetriesConvergeToOneAtomicIdentity() throws Exception {
        String registrationId = "mysql-registration-concurrent";
        String mobile = "13800000101";
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<Long> first = executor.submit(() -> registerWithRetry(start, registrationId, mobile));
            Future<Long> second = executor.submit(() -> registerWithRetry(start, registrationId, mobile));
            start.countDown();
            long firstId = first.get();
            long secondId = second.get();

            assertThat(firstId).isEqualTo(secondId);
            assertThat(accountMapper.selectCount(new QueryWrapper<IdentityAccount>().eq("subject", mobile)))
                    .isEqualTo(1L);
            assertThat(credentialMapper.selectCount(new QueryWrapper<IdentityCredential>().eq("account_id", firstId)))
                    .isEqualTo(1L);
            assertThat(lifecycleMapper
                    .selectCount(new QueryWrapper<IdentityLifecycle>().eq("registration_id", registrationId)))
                    .isEqualTo(1L);
            assertThat(outboxMapper
                    .selectCount(new QueryWrapper<OutboxEventRecord>().eq("aggregate_id", Long.toString(firstId))))
                    .isEqualTo(1L);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void profileAcknowledgementAtomicallyActivatesIdentityAndAppendsNextEvent() {
        AccountRegistration registration =
                lifecycleService.register("mysql-registration-activation", "13800000102", "MySQL User", PASSWORD);
        IdentityLifecycle lifecycle = lifecycleMapper.selectById(registration.accountId());
        List<OutboxEventRecord> events = outboxMapper.selectList(new QueryWrapper<OutboxEventRecord>()
                .eq("aggregate_id", Long.toString(registration.accountId())).orderByAsc("aggregate_version"));
        OutboxEvent acknowledgement = OutboxEvent.create("mysql-profile-ready", "UserProfile",
                Long.toString(registration.accountId()), EventTypes.USER_PROFILE_READY, "user", "1.0.0",
                new UserProfileLifecycleEventPayload(registration.accountId(), lifecycle.bindingHash(), "NORMAL",
                        events.get(0).getAggregateVersion()))
                .withAggregateVersion(1L);

        lifecycleService.handleProfileEvent(acknowledgement);

        assertThat(accountMapper.selectById(registration.accountId()).status()).isEqualTo(IdentityStatus.ACTIVE);
        assertThat(lifecycleMapper.selectById(registration.accountId()).projectionStatus())
                .isEqualTo(ProfileProjectionStatus.READY);
        var activated = lifecycleMapper.selectById(registration.accountId());
        assertThat(activated.lastTransitionVersion()).isEqualTo(activated.lastPublishedVersion());
        assertThat(activated.lastTransitionVersion()).isGreaterThan(activated.lastAcknowledgedVersion());
        assertThat(outboxMapper.selectCount(
                new QueryWrapper<OutboxEventRecord>().eq("aggregate_id", Long.toString(registration.accountId()))))
                .isEqualTo(2L);
    }

    private long registerWithRetry(CountDownLatch start, String registrationId, String mobile) throws Exception {
        start.await();
        RuntimeException lastFailure = null;
        for (int attempt = 0; attempt < 5; attempt++) {
            try {
                return lifecycleService.register(registrationId, mobile, "Concurrent User", PASSWORD).accountId();
            } catch (RuntimeException exception) {
                lastFailure = exception;
                Thread.sleep(50L * (attempt + 1));
            }
        }
        throw lastFailure;
    }

    @Test
    void deletionOnlyCommitsWithItsCurrentProofAndFinalOutboxEvent() throws Exception {
        var sql = new JdbcTemplate(MYSQL.dataSource());
        String mobile = "13800000103";
        long id = lifecycleService.register("mysql-registration-erasure", mobile, "Erase User", PASSWORD).accountId();
        var pending = lifecycleMapper.selectById(id);
        String binding = pending.bindingHash();
        consumer.onProfileEvent(receipt("mysql-erase-ready", 1, EventTypes.USER_PROFILE_READY,
                new UserProfileLifecycleEventPayload(id, binding, "NORMAL", pending.lastPublishedVersion())));
        lifecycleService.changeStatus(id, AccountLifecycleAction.DELETE, "customer request");
        long floor = lifecycleMapper.selectById(id).lastTransitionVersion();
        consumer.onProfileEvent(receipt("mysql-erase-v2", 2, EventTypes.USER_PROFILE_DELETION_COMPLETED,
                new UserProfileLifecycleEventPayload(id, binding, "CLOSED", floor, true)));
        consumer.onProfileEvent(receipt("mysql-erase-old", 3, EventTypes.USER_PROFILE_DELETION_COMPLETED,
                UserProfileLifecycleEventPayload.afterBindingRelease(id, binding, floor - 1)));
        assertThat(accountMapper.selectById(id).status()).isEqualTo(IdentityStatus.DELETION_PENDING);
        assertThat(credentialMapper.selectById(id)).isNotNull();
        assertThat(lifecycleMapper.selectById(id).lastAcknowledgedVersion()).isLessThan(floor);

        String current = receipt("mysql-erase-current", 4, EventTypes.USER_PROFILE_DELETION_COMPLETED,
                UserProfileLifecycleEventPayload.afterBindingRelease(id, binding, floor));
        sql.execute("ALTER TABLE outbox_event ADD CONSTRAINT injection_block_deleted "
                + "CHECK (event_type <> 'identity.account.deleted')");
        try {
            assertThatThrownBy(() -> consumer.onProfileEvent(current))
                    .hasStackTraceContaining("injection_block_deleted");
            assertThat(sql.queryForObject("SELECT subject FROM identity_account WHERE account_id=?", String.class, id))
                    .isEqualTo(mobile);
            assertThat(accountMapper.selectById(id).status()).isEqualTo(IdentityStatus.DELETION_PENDING);
            assertThat(credentialMapper.selectById(id)).isNotNull();
            assertThat(lifecycleMapper.selectById(id).bindingHash()).isEqualTo(binding);
            assertThat(inboxStatus(sql)).isEqualTo("FAILED");
            assertThat(profileVersion(sql, id)).isEqualTo(3);
        } finally {
            sql.execute("ALTER TABLE outbox_event DROP CHECK injection_block_deleted");
        }
        consumer.onProfileEvent(current);
        consumer.onProfileEvent(current);
        assertThat(accountMapper.selectById(id).subject()).isEqualTo("deleted-" + id);
        assertThat(accountMapper.selectById(id).status()).isEqualTo(IdentityStatus.DELETED);
        assertThat(credentialMapper.selectById(id)).isNull();
        assertThat(lifecycleMapper.selectById(id).bindingHash()).isEmpty();
        assertThat(lifecycleMapper.selectById(id).lastAcknowledgedVersion()).isEqualTo(floor);
        assertThat(inboxStatus(sql)).isEqualTo("PROCESSED");
        assertThat(profileVersion(sql, id)).isEqualTo(4);
        assertThat(outboxMapper.selectCount(new QueryWrapper<OutboxEventRecord>().eq("aggregate_id", Long.toString(id))
                .eq("event_type", EventTypes.ACCOUNT_DELETED))).isOne();
    }

    private String receipt(String eventId, long version, String type, UserProfileLifecycleEventPayload payload)
            throws Exception {
        return json.writeValueAsString(OutboxEvent
                .create(eventId, "UserProfile", Long.toString(payload.accountId()), type, "user", "1.0.0", payload)
                .withAggregateVersion(version));
    }

    private String inboxStatus(JdbcTemplate sql) {
        return sql.queryForObject("SELECT status FROM processed_message WHERE message_id='mysql-erase-current'",
                String.class);
    }

    private long profileVersion(JdbcTemplate sql, long id) {
        return sql.queryForObject("SELECT aggregate_version FROM consumed_aggregate_version WHERE aggregate_id=?",
                Long.class, Long.toString(id));
    }
}
