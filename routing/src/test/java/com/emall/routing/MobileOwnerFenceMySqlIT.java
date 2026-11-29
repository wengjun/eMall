package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

class MobileOwnerFenceMySqlIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, true);
    private ShardRouteService directory;
    private TransactionTemplate tx;
    private JdbcTemplate sql;

    @BeforeEach
    void connect() throws Exception {
        var db = MYSQL.dataSource();
        var config = new MybatisConfiguration();
        config.addMapper(ShardRouteMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        directory =
                new ShardRouteService(new SqlSessionTemplate(factory.getObject()).getMapper(ShardRouteMapper.class));
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        sql = new JdbcTemplate(db);
    }

    @Test
    void uncommittedGrantSerializesEvenAnErasureForAnotherHash() {
        String hash = "1".repeat(64);
        String other = "2".repeat(64);
        tx.executeWithoutResult(first -> {
            directory.bind("user-mobile", hash, 101, null, true);
            assertOwnerLockWait(() -> directory.releaseErasedMobile(other, 101));
            tx.executeWithoutResult(second -> directory.bind("user-mobile", other, 102, null, true));
        });
        tx.executeWithoutResult(second -> assertThat(directory.releaseErasedMobile(hash, 101)).isTrue());
        tx.executeWithoutResult(second -> {
            assertThat(directory.resolve("user-mobile", hash)).isEmpty();
            assertThat(directory.resolve("user-mobile", other).orElseThrow().shardKey()).isEqualTo(102);
        });
    }

    @Test
    void erasureWithoutARouteSerializesWithFirstGrantAndSurvivesReconnect() throws Exception {
        String hash = "3".repeat(64);
        tx.executeWithoutResult(first -> {
            assertThat(directory.releaseErasedMobile(hash, 103)).isFalse();
            assertOwnerLockWait(
                    () -> directory.reserveIfAbsent("user-mobile", hash, 103, Instant.now().plusSeconds(60)));
        });
        connect();
        assertThatThrownBy(
                () -> tx.executeWithoutResult(second -> directory.bind("user-mobile", hash, 103, null, false)))
                .isInstanceOfSatisfying(BusinessException.class,
                        error -> assertThat(error.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        tx.executeWithoutResult(second -> directory.bind("user-mobile", hash, 104, null, true));
    }

    @Test
    void abortedErasureRollsBackTheFenceAndTheRouteTogether() {
        String hash = "4".repeat(64);
        var initial = tx.execute(status -> directory.bind("user-mobile", hash, 105, null, true));
        tx.executeWithoutResult(status -> {
            assertThat(directory.releaseErasedMobile(hash, 105)).isTrue();
            status.setRollbackOnly();
        });
        tx.executeWithoutResult(status -> {
            assertThat(directory.resolve("user-mobile", hash)).contains(initial);
            assertThat(directory.changeExpiryIfCurrent(initial, null)).isPresent();
        });
    }

    private void assertOwnerLockWait(Runnable mutation) {
        assertThatThrownBy(() -> tx.executeWithoutResult(second -> {
            sql.execute("SET SESSION innodb_lock_wait_timeout = 1");
            mutation.run();
        })).isInstanceOfSatisfying(DataAccessException.class,
                error -> assertThat(error.getMostSpecificCause()).isInstanceOfSatisfying(SQLException.class,
                        sqlError -> assertThat(sqlError.getErrorCode()).isEqualTo(1205)));
    }
}
