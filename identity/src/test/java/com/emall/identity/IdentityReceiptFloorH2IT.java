package com.emall.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

class IdentityReceiptFloorH2IT {
    @Test
    void upgradesPopulatedRowsAndKeepsTheFloorWhenReissuingCommands() throws Exception {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa",
                "");
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE identity_account(account_id BIGINT PRIMARY KEY)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V3__account_lifecycle.sql")).execute(db);
        sql.update("INSERT INTO identity_account VALUES(1)");
        sql.update("INSERT INTO identity_lifecycle VALUES(1,'r','f','b','DELETION_PENDING',8,3,0,"
                + "CURRENT_TIMESTAMP,CURRENT_TIMESTAMP,CURRENT_TIMESTAMP)");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V4__profile_receipt_transition_floor.sql"))
                .execute(db);
        var config = new MybatisConfiguration();
        config.addMapper(IdentityLifecycleMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(db);
        var repository = new MybatisPlusIdentityLifecycleRepository(
                new SqlSessionTemplate(factory.getObject()).getMapper(IdentityLifecycleMapper.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        tx.executeWithoutResult(status -> {
            var legacy = repository.findByAccountIdForUpdate(1).orElseThrow();
            assertThat(legacy.lastTransitionVersion()).isZero();
            assertThat(legacy.transitionFloor()).isEqualTo(8L);
            repository.save(legacy.published(9, legacy.projectionStatus(), Instant.now()));
        });
        var reissued = repository.findByAccountId(1).orElseThrow();
        assertThat(reissued.lastPublishedVersion()).isEqualTo(9L);
        assertThat(reissued.lastTransitionVersion()).isEqualTo(8L);
    }
}
