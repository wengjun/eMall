package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.testsupport.LocalMySql;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
class DirectoryReplicaPromotionIT {
    private static final String FIRST = "1".repeat(64);
    private static final String LATE = "2".repeat(64);
    private static final String MOBILE = "3".repeat(64);

    @Test
    void aLaggingOrFencedServerCannotAnswerAuthorityReadsAndPromotionPreservesCommittedOwners(@TempDir Path work)
            throws Exception {
        Path home = Path.of(System.getProperty("emall.mysql.home"));
        try (var source = new LocalMySql(home, Files.createDirectory(work.resolve("source")), "emall_contract", "app");
                var candidate =
                        new LocalMySql(home, Files.createDirectory(work.resolve("replica")), "emall_contract", "app")) {
            source.start(31);
            candidate.start(32);
            var writer = new Node(source);
            var replica = new Node(candidate);
            assertThat(writer.string("SELECT @@server_uuid")).isNotEqualTo(replica.string("SELECT @@server_uuid"));
            String secret = UUID.randomUUID().toString().replace("-", "");
            try (var connection = DriverManager.getConnection(source.url(), "root", source.password());
                    var setup = connection.createStatement()) {
                setup.execute("SET SESSION sql_log_bin=0");
                setup.execute("CREATE USER 'replica'@'127.0.0.1' IDENTIFIED BY '" + secret + "'");
                setup.execute("GRANT REPLICATION SLAVE ON *.* TO 'replica'@'127.0.0.1'");
            }
            replica.admin.execute("SET GLOBAL super_read_only=ON");
            replica.admin.execute("CHANGE REPLICATION SOURCE TO SOURCE_HOST='127.0.0.1', SOURCE_PORT="
                    + writer.string("SELECT @@port") + ", SOURCE_USER='replica', SOURCE_PASSWORD='" + secret
                    + "', SOURCE_AUTO_POSITION=1, GET_SOURCE_PUBLIC_KEY=1");
            replica.admin.execute("START REPLICA");
            Flyway.configure().dataSource(writer.app).locations("classpath:db/migration").load().migrate();
            var first = writer.tx.execute(s -> writer.routes.bind("order-id", FIRST, 37, null, true));
            replica.awaitExecuted(writer.string("SELECT @@GLOBAL.gtid_executed"));
            assertThat(replica.rows("order-id", FIRST)).isOne();
            replica.admin.execute("STOP REPLICA SQL_THREAD");
            var late = writer.tx.execute(s -> writer.routes.bind("payment-id", LATE, 41, null, true));
            writer.tx.executeWithoutResult(s -> {
                writer.routes.bind("user-mobile", MOBILE, 43, null, true);
                assertThat(writer.routes.releaseErasedMobile(MOBILE, 43)).isTrue();
            });
            writer.admin.execute("SET GLOBAL super_read_only=ON");
            String finalSource = writer.string("SELECT @@GLOBAL.gtid_executed");
            assertThat(replica.rows("payment-id", LATE)).isZero();
            assertThat(replica.admin.queryForObject("SELECT GTID_SUBSET(?, @@GLOBAL.gtid_executed)", Integer.class,
                    finalSource)).isZero();
            assertRefusesAuthority(replica);
            assertRefusesAuthority(writer);
            replica.admin.execute("START REPLICA SQL_THREAD");
            replica.awaitExecuted(finalSource);
            assertThat(replica.rows("payment-id", LATE)).isOne();
            assertRefusesAuthority(replica);
            replica.admin.execute("STOP REPLICA");
            assertThat(writer.string("SELECT @@GLOBAL.super_read_only")).isEqualTo("1");
            replica.admin.execute("SET GLOBAL read_only=OFF");
            replica.tx.executeWithoutResult(s -> {
                assertThat(replica.routes.resolve("order-id", FIRST)).contains(first);
                assertThat(replica.routes.resolve("payment-id", LATE)).contains(late);
                assertThat(replica.routes.scan(null, 10).routes()).containsExactlyInAnyOrder(first, late);
            });
            assertThatThrownBy(
                    () -> replica.tx.execute(s -> replica.routes.bind("user-mobile", MOBILE, 43, null, true)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            err -> assertThat(err.errorCode()).isEqualTo(ErrorCode.CONFLICT));
            var replacement = replica.tx.execute(s -> replica.routes.bind("user-mobile", MOBILE, 45, null, true));
            assertThat(replacement.shardKey()).isEqualTo(45);
            assertRefusesAuthority(writer);
        }
    }

    private void assertRefusesAuthority(Node node) {
        unavailable(() -> node.tx.execute(s -> node.routes.resolve("order-id", FIRST)));
        unavailable(() -> node.tx.execute(s -> node.routes.resolve("payment-id", LATE)));
        unavailable(() -> node.tx.execute(s -> node.routes.scan(null, 10)));
        unavailable(() -> node.tx.execute(s -> node.routes.scan("z", 1)));
        unavailable(() -> node.tx.execute(s -> node.routes.bind("order-id", FIRST, 999, null, true)));
    }

    private void unavailable(Runnable read) {
        assertThatThrownBy(read::run).isInstanceOfSatisfying(BusinessException.class,
                err -> assertThat(err.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
    }

    private static final class Node {
        final DriverManagerDataSource app;
        final JdbcTemplate admin;
        final ShardRouteService routes;
        final TransactionTemplate tx;

        Node(LocalMySql db) throws Exception {
            app = new DriverManagerDataSource(db.url(), "app", db.password());
            admin = new JdbcTemplate(new DriverManagerDataSource(db.url(), "root", db.password()));
            tx = new TransactionTemplate(new DataSourceTransactionManager(app));
            var cfg = new MybatisConfiguration();
            cfg.addMapper(ShardRouteMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setConfiguration(cfg);
            factory.setDataSource(app);
            routes = new ShardRouteService(
                    new SqlSessionTemplate(factory.getObject()).getMapper(ShardRouteMapper.class));
        }

        void awaitExecuted(String gtids) {
            assertThat(gtids).isNotBlank();
            var result = admin.queryForObject("SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 8)", Integer.class, gtids);
            assertThat(result).as("candidate executed all captured source transactions").isZero();
        }

        int rows(String ns, String hash) {
            return admin.queryForObject("SELECT COUNT(*) FROM global_shard_route WHERE namespace=? AND lookup_hash=?",
                    Integer.class, ns, hash);
        }

        String string(String query) {
            return admin.queryForObject(query, String.class);
        }
    }
}
