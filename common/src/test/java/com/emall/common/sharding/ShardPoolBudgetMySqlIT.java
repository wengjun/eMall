package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.MySqlContractDatabase;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class ShardPoolBudgetMySqlIT {
    @TempDir
    static Path work;

    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Test
    void overlapAndConnectionLossRespectThePlannedBudgetAndIdleSessionsAreReclaimed() throws Exception {
        var db = MYSQL.dataSource();
        try (var observer = db.getConnection();
                var retiring = replica(db);
                var serving = replica(db);
                var replacement = replica(db)) {
            assertThat(sessionCount(observer)).as("Cold replicas").isZero();
            try (var c = serving.getConnection();
                    var d = serving.getConnection();
                    var e = replacement.getConnection();
                    var f = replacement.getConnection()) {
                long lost = id(c);
                Set<Long> retained = Set.of(lost, id(d), id(e), id(f));
                try (var a = retiring.getConnection(); var b = retiring.getConnection()) {
                    assertThat(Set.of(id(a), id(b))).doesNotContainAnyElementsOf(retained);
                    assertThat(sessionCount(observer)).as("Two steady replicas plus one surge").isEqualTo(6);
                    assertThatThrownBy(() -> borrow(serving)).isInstanceOf(SQLException.class);
                    assertThat(sessionCount(observer)).as("Saturated request must not open a seventh session")
                            .isEqualTo(6);
                }
                retiring.close();
                awaitCount(observer, 4, 10);
                try (var admin = observer.createStatement()) {
                    admin.execute("KILL CONNECTION " + lost);
                }
                assertThatThrownBy(() -> id(c)).isInstanceOf(SQLException.class);
                c.close();
                assertThat(borrow(serving)).as("Replacement connection").isNotIn(retained);
                assertThat(sessionCount(observer)).isEqualTo(4);
            }
            // Hikari runs its own housekeeping timer; no pool eviction API is called here.
            awaitCount(observer, 0, 80);
            assertThat(borrow(replacement)).isPositive();
            assertThat(sessionCount(observer)).isOne();
        }
    }

    private ManagedLazyRoutingDataSource replica(DriverManagerDataSource db) {
        var spec = new ShardDataSourceProperties.DataSourceSpec();
        spec.setJdbcUrl(db.getUrl());
        spec.setUsername(db.getUsername());
        spec.setPassword(db.getPassword());
        spec.setConnectionTimeoutMs(1200);
        spec.setValidationTimeoutMs(500);
        var config = new ShardDataSourceProperties();
        config.setDatasources(Map.of("test_shard", spec));
        config.setDefaultMaximumPoolSize(2);
        config.setPodConnectionBudget(2);
        config.setPlannedMaxReplicas(3);
        config.setConnectionHeadroomPercent(25);
        config.setDatabaseInstanceConnectionBudget(8);
        config.setGlobalConnectionBudget(8);
        config.setIdleTimeoutMs(10_000);
        return (ManagedLazyRoutingDataSource) new ShardRoutingAutoConfiguration().routedDataSource(config,
                new ShardRoutingProperties(), new DefaultListableBeanFactory().getBeanProvider(MeterRegistry.class));
    }

    private long borrow(DataSource source) throws SQLException {
        try (var connection = source.getConnection()) {
            return id(connection);
        }
    }

    private long id(Connection connection) throws SQLException {
        return scalar(connection, "SELECT CONNECTION_ID()");
    }

    private long sessionCount(Connection observer) throws SQLException {
        return scalar(observer, "SELECT COUNT(*) FROM information_schema.processlist "
                + "WHERE user = SUBSTRING_INDEX(CURRENT_USER(), '@', 1) AND id <> CONNECTION_ID()");
    }

    private long scalar(Connection connection, String sql) throws SQLException {
        try (var query = connection.createStatement(); var result = query.executeQuery(sql)) {
            assertThat(result.next()).isTrue();
            return result.getLong(1);
        }
    }

    private void awaitCount(Connection observer, long expected, int seconds) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (sessionCount(observer) != expected && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertThat(sessionCount(observer)).as("Server-side application sessions").isEqualTo(expected);
    }
}
