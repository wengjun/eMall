package com.emall.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.idempotency.IdempotencyKey;
import com.emall.common.idempotency.IdempotencyRecordMapper;
import com.emall.common.idempotency.IdempotencyService;
import com.emall.common.idempotency.MybatisPlusIdempotencyRepositorySupport;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.common.task.InMemoryDistributedTaskLock;
import com.emall.common.task.PartitionedShardWorkCoordinator;
import com.emall.order.domain.Order;
import com.emall.order.domain.OrderClientType;
import com.emall.order.domain.OrderStatus;
import com.emall.order.job.OrderRoutePublicationJob;
import com.emall.order.repository.MybatisPlusOrderRepository;
import com.emall.order.repository.OrderMapper;
import com.emall.order.repository.OrderRouteMapper;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class OrderRoutePublicationIT {
    @org.junit.jupiter.api.Test
    void migratedDatabaseFencesLateOwnerAndProtectsRenewedLease(@TempDir Path temp) throws Exception {
        var db = database(temp);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V5__idempotency_record.sql")).execute(db);
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE idempotency_record_archive AS SELECT * FROM idempotency_record");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V17__fence_idempotent_attempts.sql"))
                .execute(db);
        var repo = new MybatisPlusIdempotencyRepositorySupport(session(db).getMapper(IdempotencyRecordMapper.class)) {
        };
        var at = Instant.parse("2026-01-01T00:00:00Z");
        var ttl = java.time.Duration.ofSeconds(30);
        var old = new IdempotencyService(repo, Clock.fixed(at, java.time.ZoneOffset.UTC), ttl, ttl);
        var next = new IdempotencyService(repo, Clock.fixed(at.plusSeconds(31), java.time.ZoneOffset.UTC), ttl, ttl);
        var key = IdempotencyKey.of("order", "7", "retry", "create");
        String digest = old.digest("same request");
        var first = old.begin(key, "order", "7", digest).record();
        var second = next.begin(key, "order", "7", digest).record();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> old.markSucceeded(first, digest))
                .isInstanceOf(com.emall.common.exception.BusinessException.class);
        assertThat(repo.deleteExpired(at.plusSeconds(32), 10)).isZero();
        next.markSucceeded(second, digest);
        assertThat(repo.find(key.storageKey()).orElseThrow().attemptId()).isEqualTo(second.attemptId());
        assertThat(repo.deleteExpired(at.plusSeconds(62), 10)).isOne();
        assertThat(repo.find(key.storageKey())).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void recoveryAfterProcessDeathPublishesOnlyCommittedOrders(boolean commit, @TempDir Path temp) throws Exception {
        var argsFile = temp.resolve("classpath");
        Files.writeString(argsFile, "-cp \"" + System.getProperty("java.class.path").replace('\\', '/') + "\"");
        var log = temp.resolve("child.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "@" + argsFile, getClass().getName(), temp.toString(), String.valueOf(commit)).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(45, TimeUnit.SECONDS)).isTrue();
            assertThat(child.exitValue()).as(Files.readString(log)).isEqualTo(73);
        } finally {
            child.destroyForcibly();
        }
        var db = database(temp);
        var sql = new JdbcTemplate(db);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM order_record", Integer.class)).isEqualTo(commit ? 1 : 0);
        assertThat(makeDue(sql)).isEqualTo(commit ? 1 : 0);
        var directory = spy(ShardRouteIndex.local());
        doThrow(new IllegalStateException("directory disconnected")).doCallRealMethod().when(directory)
                .publishCommittedUnique(eq("order-request"), eq("req"), eq(7L), any());
        try (var worker = new PartitionedShardWorkCoordinator(ShardRoutingOperations.noop(),
                new InMemoryDistributedTaskLock(Clock.systemUTC(), "restarted"))) {
            var job = new OrderRoutePublicationJob(session(db).getMapper(OrderRouteMapper.class), directory, worker);
            job.recover();
            if (commit) {
                assertThat(directory.authoritativeOwner("order-id", "101")).hasValue(7L);
                assertThat(directory.authoritativeOwner("order-request", "req")).isEmpty();
                assertThat(makeDue(sql)).isOne();
            }
            job.recover();
        }
        for (var owner : java.util.List.of(directory.authoritativeOwner("order-id", "101"),
                directory.authoritativeOwner("order-request", "req"))) {
            assertThat(owner.orElse(-1)).isEqualTo(commit ? 7 : -1);
        }
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM order_route_index WHERE publish_due_at IS NOT NULL",
                Integer.class)).isZero();
        var mappers = session(db);
        var repo = new MybatisPlusOrderRepository(mappers.getMapper(OrderMapper.class),
                mappers.getMapper(OrderRouteMapper.class));
        var audit = new com.emall.order.api.OrderRouteAuditController(repo, ShardRoutingOperations.noop(), directory,
                new com.emall.common.sharding.ShardRouteDirectoryProperties(), "test-token");
        assertThat(audit.audit(101, 7, "req", "test-token").data().orderRow()).isEqualTo(commit ? "MATCH" : "ABSENT");
        if (!commit) {
            directory.bindUnique("order-id", "101", 7);
            assertThat(audit.audit(101, 7, "req", "test-token").data())
                    .isEqualTo(new com.emall.order.api.OrderRouteAuditController.Audit("ABSENT", "MATCH", "ABSENT"));
        }
    }

    private static int makeDue(JdbcTemplate sql) {
        return sql.update("UPDATE order_route_index SET publish_due_at = ? WHERE publish_due_at IS NOT NULL",
                java.time.LocalDateTime.now(java.time.ZoneOffset.UTC).minusSeconds(1));
    }

    public static void main(String[] args) throws Exception {
        var db = database(Path.of(args[0]));
        new ResourceDatabasePopulator(new ClassPathResource("payment-consumer-contract.sql"),
                new ClassPathResource("db/migration/V10__order_route_index.sql"),
                new ClassPathResource("db/migration/V18__order_route_publication.sql")).execute(db);
        var session = session(db);
        var repo = new MybatisPlusOrderRepository(session.getMapper(OrderMapper.class),
                session.getMapper(OrderRouteMapper.class));
        var now = Instant.now();
        new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(tx -> {
            repo.save(new Order(101, "req", 7, 3, 1, OrderClientType.WEB, "test", "test", BigDecimal.ONE,
                    BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ONE, "CNY", 1, null, "req", OrderStatus.CREATED, null,
                    now, now));
            repo.saveRoute(101, "req", 7);
            if (!Boolean.parseBoolean(args[1])) {
                Runtime.getRuntime().halt(73);
            }
        });
        Runtime.getRuntime().halt(73);
    }

    private static DriverManagerDataSource database(Path temp) {
        return new DriverManagerDataSource("jdbc:h2:file:" + temp.resolve("orders") + ";MODE=MySQL;WRITE_DELAY=0", "sa",
                "");
    }

    private static SqlSessionTemplate session(DataSource db) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(IdempotencyRecordMapper.class);
        config.addMapper(OrderMapper.class);
        config.addMapper(OrderRouteMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(config);
        return new SqlSessionTemplate(factory.getObject());
    }
}
