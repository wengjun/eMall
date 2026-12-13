package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.testsupport.LocalMySql;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

final class DirectoryMySqlNode {
    final DriverManagerDataSource app;
    final JdbcTemplate admin;
    final ShardRouteService routes;
    final TransactionTemplate tx;

    DirectoryMySqlNode(LocalMySql db) throws Exception {
        app = new DriverManagerDataSource(db.url(), "app", db.password());
        admin = new JdbcTemplate(new DriverManagerDataSource(db.url(), "root", db.password()));
        tx = new TransactionTemplate(new DataSourceTransactionManager(app));
        var cfg = new MybatisConfiguration();
        cfg.addMapper(ShardRouteMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(cfg);
        factory.setDataSource(app);
        routes = new ShardRouteService(new SqlSessionTemplate(factory.getObject()).getMapper(ShardRouteMapper.class));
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
