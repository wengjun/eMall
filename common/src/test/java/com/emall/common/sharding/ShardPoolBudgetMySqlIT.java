package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.MySqlContractDatabase;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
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
    void drainingAndLiveGenerationsShareOneDatabaseWithUnshardedPools() throws Exception {
        var db = MYSQL.dataSource();
        // Per generation: two steady shard replicas, one surge replica and one
        // directory pool.
        try (var observer = db.getConnection();
                var oldA = replica(db, 6);
                var oldB = replica(db, 6);
                var oldSurge = replica(db, 6);
                var oldDirectory = directoryPool(db);
                var newA = replica(db, 6);
                var newB = replica(db, 6);
                var newSurge = replica(db, 6);
                var newDirectory = directoryPool(db)) {
            var old = List.<DataSource>of(oldA, oldB, oldSurge, oldDirectory);
            var live = List.<DataSource>of(newA, newB, newSurge, newDirectory);
            var held = new ArrayList<Connection>();
            var sessions = new HashSet<Long>();
            try {
                for (var pools : List.of(old, live)) {
                    for (var pool : pools) {
                        for (int i = 0; i < 2; i++) {
                            var connection = pool.getConnection();
                            held.add(connection);
                            assertThat(sessions.add(id(connection))).isTrue();
                        }
                    }
                    assertThat(sessionCount(observer)).isEqualTo(held.size());
                }
                assertThatThrownBy(() -> borrow(newSurge)).isInstanceOf(SQLException.class);
                assertThatThrownBy(() -> borrow(newDirectory)).isInstanceOf(SQLException.class);
                assertThat(sessionCount(observer)).isEqualTo(16);
                for (var session : held.subList(0, 8)) {
                    session.close();
                }
                oldA.close();
                oldB.close();
                oldSurge.close();
                oldDirectory.close();
                awaitCount(observer, 8, 10);
                for (var session : held.subList(8, 16)) {
                    assertThat(id(session)).isPositive();
                }
            } finally {
                for (var session : held) {
                    session.close();
                }
            }
        }
    }

    private HikariDataSource directoryPool(DriverManagerDataSource db) {
        var config = new HikariConfig();
        config.setJdbcUrl(db.getUrl());
        config.setUsername(db.getUsername());
        config.setPassword(db.getPassword());
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1200);
        config.setInitializationFailTimeout(-1);
        return new HikariDataSource(config);
    }

    @Test
    void allPoolsLoseTheDatabaseAndRecoverWithoutExceedingTheApplicationSessionBudget() throws Exception {
        var db = MYSQL.dataSource();
        // This extension owns the disposable database. Never change an externally
        // supplied server.
        try (var admin = DriverManager.getConnection(db.getUrl(), "root", db.getPassword());
                var primary = replica(db);
                var secondary = replica(db);
                var surge = replica(db);
                var sql = admin.createStatement()) {
            var replicas = List.of(primary, secondary, surge);
            var workers = Executors.newFixedThreadPool(6);
            var release = new CountDownLatch(1);
            try {
                var previous = new HashSet<Long>();
                try (var a = primary.getConnection();
                        var b = secondary.getConnection();
                        var c = surge.getConnection()) {
                    for (var open : List.of(a, b, c)) {
                        previous.add(id(open));
                    }
                    assertThat(previous).hasSize(3);
                    sql.execute("SET GLOBAL offline_mode = ON");
                    for (var open : List.of(a, b, c)) {
                        assertThatThrownBy(() -> id(open)).isInstanceOf(SQLException.class);
                    }
                }
                var unavailable = new ArrayList<Future<Boolean>>();
                var start = new CountDownLatch(1);
                long beforeFailure = status(admin, "Connections");
                for (int i = 0; i < 6; i++) {
                    var pool = replicas.get(i % replicas.size());
                    unavailable.add(workers.submit(() -> {
                        start.await();
                        try {
                            borrow(pool);
                            return false;
                        } catch (SQLException expected) {
                            return true;
                        }
                    }));
                }
                start.countDown();
                for (var attempt : unavailable) {
                    assertThat(attempt.get(8, TimeUnit.SECONDS)).as("Offline borrow rejected").isTrue();
                }
                long failedAttempts = status(admin, "Connections") - beforeFailure;
                assertThat(failedAttempts).isPositive();
                assertThat(applicationSessions(admin, db.getUsername())).isZero();

                var acquired = new CountDownLatch(6);
                var lastAcquisition = new java.util.concurrent.atomic.AtomicLong();
                var recovered = new ArrayList<Future<Long>>();
                long beforeRecovery = status(admin, "Connections");
                long restoredAt = System.nanoTime();
                sql.execute("SET GLOBAL offline_mode = OFF");
                for (int i = 0; i < 6; i++) {
                    var pool = replicas.get(i % replicas.size());
                    recovered.add(workers.submit(() -> {
                        try (var open = pool.getConnection()) {
                            long session = id(open);
                            lastAcquisition.accumulateAndGet(System.nanoTime(), Math::max);
                            acquired.countDown();
                            if (!release.await(15, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("Recovery assertion did not finish");
                            }
                            return session;
                        }
                    }));
                }
                long established = beforeRecovery;
                long peakWindow = 0;
                for (int second = 0; second < 8; second++) {
                    TimeUnit.SECONDS.sleep(1);
                    long attempts = status(admin, "Connections");
                    peakWindow = Math.max(peakWindow, attempts - established);
                    established = attempts;
                    if (acquired.getCount() == 0) {
                        break;
                    }
                }
                assertThat(acquired.getCount()).as("All three pools recover without restart").isZero();
                long recoveryMillis = TimeUnit.NANOSECONDS.toMillis(lastAcquisition.get() - restoredAt);
                assertThat(applicationSessions(admin, db.getUsername())).as("Six held business sessions").isEqualTo(6);
                assertThatThrownBy(() -> borrow(primary)).as("No seventh slot").isInstanceOf(SQLException.class);
                assertThat(applicationSessions(admin, db.getUsername())).as("No overflow session").isEqualTo(6);
                release.countDown();
                var newSessions = new HashSet<Long>();
                for (var request : recovered) {
                    newSessions.add(request.get(5, TimeUnit.SECONDS));
                }
                assertThat(newSessions).hasSize(6).doesNotContainAnyElementsOf(previous);
                org.slf4j.LoggerFactory.getLogger(getClass())
                        .info("MySQL offline drill: {} offline attempts, {} recovery attempts, peak {} per sample, "
                                + "six slots ready in {} ms", failedAttempts, established - beforeRecovery, peakWindow,
                                recoveryMillis);
            } finally {
                release.countDown();
                workers.shutdownNow();
                sql.execute("SET GLOBAL offline_mode = OFF");
            }
        }
    }

    private long status(Connection admin, String name) throws SQLException {
        try (var query = admin.prepareStatement(
                "SELECT VARIABLE_VALUE FROM performance_schema.global_status WHERE VARIABLE_NAME=?")) {
            query.setString(1, name);
            try (var result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getLong(1);
            }
        }
    }

    private long applicationSessions(Connection admin, String user) throws SQLException {
        try (var query = admin.prepareStatement("SELECT COUNT(*) FROM information_schema.processlist WHERE user=?")) {
            query.setString(1, user);
            try (var result = query.executeQuery()) {
                assertThat(result.next()).isTrue();
                return result.getLong(1);
            }
        }
    }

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
        return replica(db, 3);
    }

    private ManagedLazyRoutingDataSource replica(DriverManagerDataSource db, int plannedReplicas) {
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
        config.setPlannedMaxReplicas(plannedReplicas);
        config.setConnectionHeadroomPercent(25);
        config.setDatabaseInstanceConnectionBudget(8 * plannedReplicas / 3);
        config.setGlobalConnectionBudget(8 * plannedReplicas / 3);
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
