package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.LocalMySql;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

class MigrationTargetExecutorIT {
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4").withDatabaseName("emall_user")
            .withUsername("migration_user").withPassword("migration_password");

    @TempDir
    static Path work;
    private static LocalMySql local;
    private static String url;
    private static String user;
    private static String password;
    private final MigrationTargetExecutor executor = new MigrationTargetExecutor();

    @BeforeAll
    static void startMySql() throws Exception {
        String home = System.getProperty("emall.mysql.home");
        if (home != null && !home.isBlank()) {
            local = new LocalMySql(Path.of(home), work, "emall_user", "migration_user");
            local.start();
            url = local.url();
            user = "migration_user";
            password = local.password();
        } else {
            requireDocker();
            MYSQL.start();
            url = MYSQL.getJdbcUrl();
            user = MYSQL.getUsername();
            password = MYSQL.getPassword();
        }
    }

    @AfterAll
    static void stopMySql() throws Exception {
        if (local != null) {
            local.close();
        } else if (MYSQL.isRunning()) {
            MYSQL.stop();
        }
    }

    @Test
    void migratesServiceScopedAssetAndCreatesPhysicalTablesIdempotently() throws SQLException {
        MigrationTarget target =
                target(url, user, password, List.of("classpath:db/migration"), "flyway_schema_history", true);

        executor.execute(target);
        executor.execute(target);

        assertThat(tableExists("flyway_schema_history")).isTrue();
        assertThat(tableExists("user_account")).isTrue();
        assertThat(tableExists("user_account_00")).isTrue();
        assertThat(tableExists("user_account_01")).isTrue();
        assertThat(appliedMigrationCount()).isEqualTo(1);
    }

    @Test
    void upgradesPopulatedOrderAndPaymentTablesWithoutSilentlyAcceptingDrift() throws SQLException {
        try (Connection connection = connection(); Statement sql = connection.createStatement()) {
            try {
                sql.execute("CREATE TABLE payment_order (order_id BIGINT NOT NULL, status VARCHAR(24) NOT NULL)");
                sql.execute("CREATE TABLE payment_order_00 LIKE payment_order");
                sql.execute("INSERT INTO payment_order_00 VALUES (1,'CREATED'), (1,'CLOSED')");
                sql.execute("CREATE UNIQUE INDEX uk_payment_order_intent ON payment_order "
                        + "((CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END))");
                var payment = PhysicalTableSchema.inspect(connection, "payment_order");
                payment.ensure(connection, "payment_order", "payment_order_00");
                payment.ensure(connection, "payment_order", "payment_order_00");
                assertThatThrownBy(() -> sql.execute("INSERT INTO payment_order_00 VALUES (1,'CREATED')"))
                        .isInstanceOf(java.sql.SQLIntegrityConstraintViolationException.class);
                sql.execute("CREATE TABLE order_record (order_id BIGINT PRIMARY KEY, status VARCHAR(24) NOT NULL)");
                sql.execute("CREATE TABLE order_record_00 LIKE order_record");
                sql.execute("INSERT INTO order_record_00 VALUES (1,'CREATED')");
                sql.execute("ALTER TABLE order_record ADD COLUMN retry_attempts INT NOT NULL DEFAULT 0, "
                        + "ADD COLUMN next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6), "
                        + "ADD INDEX idx_order_due (status, next_retry_at, order_id)");
                var orders = PhysicalTableSchema.inspect(connection, "order_record");
                orders.ensure(connection, "order_record", "order_record_00");
                try (var rows = sql
                        .executeQuery("SELECT retry_attempts, next_retry_at FROM order_record_00 WHERE order_id=1")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isZero();
                    assertThat(rows.getTimestamp(2)).isNotNull();
                }
                sql.execute("ALTER TABLE order_record_00 ALTER COLUMN retry_attempts SET DEFAULT 7");
                assertThatThrownBy(() -> orders.ensure(connection, "order_record", "order_record_00"))
                        .isInstanceOf(SQLException.class).hasMessageContaining("drift");
            } finally {
                sql.execute("DROP TABLE IF EXISTS order_record_00, order_record, payment_order_00, payment_order");
            }
        }
    }

    @Test
    void failsWhenMigrationAssetsAreMissing() {
        MigrationTarget target =
                target(url, user, password, List.of("classpath:migrations/missing"), "missing_history", false);

        assertThatThrownBy(() -> executor.execute(target)).isInstanceOf(RuntimeException.class)
                .hasMessageContaining("classpath:migrations/missing");
    }

    @Test
    void interruptedPaymentIndexUpgradeRejectsDuplicatesAndCanResume() throws SQLException {
        try (var db = connection(); var sql = db.createStatement()) {
            try {
                sql.execute("CREATE TABLE payment_order (id BIGINT PRIMARY KEY, order_id BIGINT NOT NULL,"
                        + " status VARCHAR(24) NOT NULL)");
                sql.execute("CREATE TABLE payment_order_07 LIKE payment_order");
                sql.execute("INSERT INTO payment_order_07 VALUES (1,10,'CREATED'),(2,10,'CREATED')");
                sql.execute("CREATE UNIQUE INDEX uk_payment_order_intent ON payment_order "
                        + "((CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END))");
                var template = PhysicalTableSchema.inspect(db, "payment_order");
                assertThatThrownBy(() -> template.ensure(db, "payment_order", "payment_order_07"))
                        .isInstanceOf(SQLException.class).hasMessageContaining("Duplicate entry");
                var partial = PhysicalTableSchema.inspect(db, "payment_order_07");
                assertThat(partial.columns()).containsKey("emall_active_intent_order_id");
                assertThat(partial.indexes()).doesNotContainKey("uk_payment_order_intent");
                sql.execute("UPDATE payment_order_07 SET status='CLOSED' WHERE id=2");
                template.ensure(db, "payment_order", "payment_order_07");
                template.ensure(db, "payment_order", "payment_order_07");
                assertThatThrownBy(() -> sql.execute("UPDATE payment_order_07 SET status='CREATED' WHERE id=2"))
                        .isInstanceOf(java.sql.SQLIntegrityConstraintViolationException.class);
                sql.execute("INSERT INTO payment_order_07 VALUES (3,10,'CLOSED')");
                sql.execute("ALTER TABLE payment_order_07 DROP INDEX uk_payment_order_intent");
                sql.execute("ALTER TABLE payment_order_07 MODIFY COLUMN emall_active_intent_order_id BIGINT "
                        + "GENERATED ALWAYS AS (id) VIRTUAL INVISIBLE");
                assertThatThrownBy(() -> template.ensure(db, "payment_order", "payment_order_07"))
                        .isInstanceOf(SQLException.class).hasMessageContaining("column drift");
            } finally {
                sql.execute("DROP TABLE IF EXISTS payment_order_07, payment_order");
            }
        }
    }

    @Test
    void metadataLockStallsOnlyTheAffectedShardAndTheUpgradeCanRetry() throws SQLException {
        try (var migration = connection();
                var sql = migration.createStatement();
                var writer = connection();
                var business = writer.createStatement()) {
            try {
                sql.execute("CREATE TABLE order_route_index (order_id BIGINT PRIMARY KEY)");
                sql.execute("CREATE TABLE order_route_index_03 LIKE order_route_index");
                sql.execute("CREATE TABLE order_route_index_04 LIKE order_route_index");
                sql.execute("INSERT INTO order_route_index_03 VALUES (3)");
                sql.execute("ALTER TABLE order_route_index ADD publish_due_at TIMESTAMP(6) NULL,"
                        + " ADD INDEX idx_order_route_due(publish_due_at,order_id)");
                var template = PhysicalTableSchema.inspect(migration, "order_route_index");
                sql.execute("SET SESSION lock_wait_timeout=1");
                writer.setAutoCommit(false);
                try (var held = business.executeQuery("SELECT order_id FROM order_route_index_03 FOR UPDATE")) {
                    assertThat(held.next()).isTrue();
                }
                assertThatThrownBy(() -> template.ensure(migration, "order_route_index", "order_route_index_03"))
                        .rootCause().isInstanceOfSatisfying(SQLException.class,
                                failure -> assertThat(failure.getErrorCode()).isEqualTo(1205));
                template.ensure(migration, "order_route_index", "order_route_index_04");
                sql.execute("INSERT INTO order_route_index_04(order_id) VALUES (4)");
                writer.commit();
                template.ensure(migration, "order_route_index", "order_route_index_03");
                assertThat(PhysicalTableSchema.inspect(migration, "order_route_index_03")).isEqualTo(template);
                try (var rows = sql.executeQuery("SELECT order_id FROM order_route_index_03")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(3);
                }
            } finally {
                if (!writer.getAutoCommit()) {
                    writer.rollback();
                }
                sql.execute("DROP TABLE IF EXISTS order_route_index_03, order_route_index_04, order_route_index");
            }
        }
    }

    private MigrationTarget target(String jdbcUrl, String username, String password, List<String> locations,
            String historyTable, boolean createPhysicalTables) {
        return new MigrationTarget("user", "default", 0, "emall_user", jdbcUrl, username, password, locations,
                historyTable, "integration-test", "it-batch", false, false, createPhysicalTables,
                createPhysicalTables
                        ? List.of(new PhysicalTableRule("user_account", "user_account", 2, "cell-a"))
                        : List.of(),
                MigrationPhase.EXPAND, false, "", "");
    }

    private boolean tableExists(String tableName) throws SQLException {
        try (Connection connection = connection();
                ResultSet tables = connection.getMetaData().getTables(connection.getCatalog(), null, tableName,
                        new String[]{"TABLE"})) {
            return tables.next();
        }
    }

    private int appliedMigrationCount() throws SQLException {
        try (Connection connection = connection();
                Statement statement = connection.createStatement();
                ResultSet rows = statement.executeQuery(
                        "SELECT COUNT(*) FROM flyway_schema_history WHERE success = 1 AND type = 'SQL'")) {
            rows.next();
            return rows.getInt(1);
        }
    }

    private Connection connection() throws SQLException {
        return DriverManager.getConnection(url, user, password);
    }

    private static void requireDocker() {
        boolean available = DockerClientFactory.instance().isDockerAvailable();
        if (!available && Boolean.getBoolean("emall.integration.require-docker")) {
            throw new IllegalStateException("Docker is required for production integration tests");
        }
        Assumptions.assumeTrue(available, "Docker is unavailable");
    }
}
