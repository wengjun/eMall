package com.emall.user.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import com.emall.user.domain.UserAccount;
import com.emall.user.domain.UserStatus;
import com.emall.common.event.AccountLifecycleEventPayload;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OutboxEvent;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.region.OwnershipGuard;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.messaging.AggregateVersionRecord;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.ProcessedMessageRecord;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.outbox.OutboxEventRecord;
import com.emall.user.messaging.IdentityAccountEventConsumer;
import com.emall.user.service.UserService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

@SpringBootTest(properties = {"emall.storage=jdbc", "spring.flyway.enabled=true",
        "spring.kafka.listener.auto-startup=false", "spring.task.scheduling.enabled=false",
        "emall.events.outbox-publish-delay=1h", "emall.user.release-delay=1h"})
@EnabledIf("dockerIsAvailable")
class UserRepositoryIT {
    static final MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4").withDatabaseName("emall_user")
            .withUsername("emall").withPassword("emall").withStartupTimeout(Duration.ofMinutes(2));

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private IdentityAccountEventConsumer identityEventConsumer;

    @Autowired
    private UserOutboxEventMapper outboxMapper;

    @Autowired
    private ProcessedMessageRecordMapper processedMessageMapper;

    @Autowired
    private AggregateVersionRecordMapper aggregateVersionMapper;

    @Autowired
    private ObjectMapper objectMapper;

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> mysql().getJdbcUrl());
        registry.add("spring.datasource.username", () -> mysql().getUsername());
        registry.add("spring.datasource.password", () -> mysql().getPassword());
    }

    @AfterAll
    static void stopMysql() {
        mysql.stop();
    }

    static boolean dockerIsAvailable() {
        return DockerIntegrationSupport.isDockerAvailable();
    }

    @Test
    void racingRegistrationsAndProfileMutationsPreserveOwnershipAndRestrictions() throws Exception {
        var db = new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),
                mysql.getUsername(), mysql.getPassword());
        ProfileMutationContract.exercise(db);
    }

    @Test
    void recoversErasedMobileOwnershipAfterProfileCommit() throws Exception {
        var db = new org.springframework.jdbc.datasource.DriverManagerDataSource(mysql.getJdbcUrl(),
                mysql.getUsername(), mysql.getPassword());
        MobileReleaseContract.exercise(db);
        DeletionReceiptContract.exercise(db);
    }

    @Test
    void savesAndLoadsUserAccountThroughMybatisPlusAndFlyway() {
        Instant now = Instant.now();
        UserAccount user = new UserAccount(1L, "15500000000", "tester", UserStatus.NORMAL, now, now);

        userRepository.create(user);

        assertThat(userRepository.findByMobile("15500000000")).isPresent().get().extracting(UserAccount::userId)
                .isEqualTo(1L);
    }

    @Test
    void atomicallyProjectsIdentityEventAndDeduplicatesRedelivery() throws Exception {
        long accountId = 2L;
        String mobile = "15500000001";
        String bindingHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                .digest(("identity-binding-v1:" + mobile).getBytes(StandardCharsets.UTF_8)));
        OutboxEvent event = OutboxEvent
                .create("mysql-identity-register-2", "IdentityAccount", Long.toString(accountId),
                        EventTypes.ACCOUNT_REGISTERED, "identity", "1.0.0", new AccountLifecycleEventPayload(accountId,
                                mobile, "Projection User", bindingHash, "PENDING_PROFILE", "registration"))
                .withAggregateVersion(1L);
        String message = objectMapper.writeValueAsString(event);

        identityEventConsumer.onIdentityEvent(message);
        identityEventConsumer.onIdentityEvent(message);

        assertThat(userRepository.findById(accountId)).isPresent();
        assertThat(outboxMapper
                .selectCount(new QueryWrapper<OutboxEventRecord>().eq("aggregate_id", Long.toString(accountId))))
                .isEqualTo(1L);
        assertThat(processedMessageMapper
                .selectCount(new QueryWrapper<ProcessedMessageRecord>().eq("message_id", event.eventId())))
                .isEqualTo(1L);
        assertThat(aggregateVersionMapper.selectCount(new QueryWrapper<AggregateVersionRecord>()
                .eq("aggregate_id", Long.toString(accountId)).eq("aggregate_version", 1L))).isEqualTo(1L);
    }

    @Test
    void registrationRollbackOnlyReleasesItsOwnNewReservation() {
        var tx = new TransactionTemplate(transactionManager);
        var routes = ShardRouteIndex.local();
        var ids = new SnowflakeIdGenerator(1);
        var service =
                new UserService(userRepository, ids, ShardRoutingOperations.noop(), OwnershipGuard.noop(), routes);
        var unavailable = mock(UserRepository.class);
        doThrow(new IllegalStateException("read failed")).when(unavailable).findById(7301L);
        var faulty = new UserService(unavailable, ids, ShardRoutingOperations.noop(), OwnershipGuard.noop(), routes);
        String existing = "15500007301";
        String unclaimed = "15500007302";

        tx.executeWithoutResult(status -> service.register(7301L, existing, "original"));
        for (String mobile : new String[]{existing, unclaimed}) {
            assertThatThrownBy(() -> tx.executeWithoutResult(status -> faulty.register(7301L, mobile, "retry")))
                    .hasMessage("read failed");
        }
        assertThat(routes.authoritativeOwner("user-mobile", existing)).hasValue(7301L);
        assertThat(routes.authoritativeOwner("user-mobile", unclaimed)).isEmpty();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> service.register(7302L, existing, "other")))
                .isInstanceOf(BusinessException.class).hasMessage("mobile already registered");
        tx.executeWithoutResult(status -> service.register(7302L, unclaimed, "other"));
        assertThat(userRepository.findByMobile(existing)).get().extracting(UserAccount::userId).isEqualTo(7301L);
        assertThat(userRepository.findByMobile(unclaimed)).get().extracting(UserAccount::userId).isEqualTo(7302L);
    }

    private static MySQLContainer<?> mysql() {
        if (!mysql.isRunning()) {
            mysql.start();
        }
        return mysql;
    }
}
