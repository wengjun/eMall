package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.LocalMySql;
import com.emall.testsupport.DockerIntegrationSupport;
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
        if (home != null && !home.isBlank() && !Boolean.getBoolean("emall.integration.require-docker")) {
            local = new LocalMySql(Path.of(home), work, "emall_user", "migration_user");
            local.start();
            url = local.url();
            user = "migration_user";
            password = local.password();
        } else {
            Assumptions.assumeTrue(DockerIntegrationSupport.isDockerAvailable(), "Docker is unavailable");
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
    void isolatedCanaryMigratesShardZeroWithoutTouchingTheBaseDatabase() throws SQLException {
        try (var root = DriverManager.getConnection(url, "root", password); var sql = root.createStatement()) {
            sql.execute("CREATE DATABASE emall_user_00");
            sql.execute("GRANT ALL PRIVILEGES ON emall_user_00.* TO 'migration_user'@'%'");
            var properties = new MigrationRunnerProperties();
            properties.setService("user");
            properties.setDatabaseShardCount(8);
            properties.setJdbcUrlTemplate(url.replace("/emall_user", "/{database}"));
            properties.setUsername(user);
            properties.setPassword(password);
            properties.setLocations(List.of("classpath:db/migration"));
            properties.setHistoryTable("canary_migration_history");
            executor.execute(properties.expandTargets().get(0));
            try (var rows = sql.executeQuery("SELECT table_schema FROM information_schema.tables "
                    + "WHERE table_name='canary_migration_history'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("emall_user_00");
                assertThat(rows.next()).isFalse();
            }
        }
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
    void provisionedMigrationAccountsCanOnlyUseTheirOwnServiceDatabase() throws Exception {
        var services = List.of("routing", "user", "product", "inventory", "order", "payment", "identity", "risk");
        String script = Files.readString(Path.of("../ops/mysql/init/01-create-databases.sql"));
        try (var root = DriverManager.getConnection(url + (url.contains("?") ? "&" : "?") + "allowMultiQueries=true",
                "root", password); var sql = root.createStatement()) {
            sql.execute(script);
            while (sql.getMoreResults() || sql.getUpdateCount() != -1) {
                // Consume all results so later bootstrap errors cannot be mistaken for success.
            }
        }
        for (String service : services) {
            try (var account = DriverManager.getConnection(url.replace("/emall_user", "/emall_" + service),
                    service + "_migration", "local-migration-only"); var sql = account.createStatement()) {
                sql.execute("CREATE TABLE migration_scope_probe(id BIGINT PRIMARY KEY)");
                sql.execute("DROP TABLE migration_scope_probe");
                for (String other : services) {
                    if (!service.equals(other)) {
                        assertThatThrownBy(() -> sql.execute("USE emall_" + other))
                                .as("%s cannot use %s", service, other).isInstanceOfSatisfying(SQLException.class,
                                        e -> assertThat(e.getErrorCode()).isEqualTo(1044));
                    }
                }
            }
        }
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
    void upgradesAnExistingStatementShardAndPreservesPendingWork() throws SQLException {
        try (var db = connection(); var sql = db.createStatement()) {
            try {
                sql.execute("CREATE TABLE payment_channel_statement(statement_id BIGINT PRIMARY KEY,"
                        + " reconciled BOOLEAN NOT NULL)");
                sql.execute("CREATE TABLE payment_channel_statement_00 LIKE payment_channel_statement");
                sql.execute("INSERT INTO payment_channel_statement_00 VALUES (7,FALSE)");
                sql.execute("ALTER TABLE payment_channel_statement ADD reconcile_attempt BIGINT NOT NULL DEFAULT 0,"
                        + " ADD review_required BOOLEAN NOT NULL DEFAULT FALSE,"
                        + " ADD next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),"
                        + " ADD INDEX idx_statement_due(reconciled, review_required, next_attempt_at, statement_id)");
                var template = PhysicalTableSchema.inspect(db, "payment_channel_statement");
                template.ensure(db, "payment_channel_statement", "payment_channel_statement_00");
                template.ensure(db, "payment_channel_statement", "payment_channel_statement_00");
                try (var rows = sql.executeQuery("SELECT statement_id FROM payment_channel_statement_00 WHERE "
                        + "reconciled=FALSE AND review_required=FALSE AND reconcile_attempt=0"
                        + " AND next_attempt_at<=CURRENT_TIMESTAMP(6)")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getLong(1)).isEqualTo(7);
                }
            } finally {
                sql.execute("DROP TABLE IF EXISTS payment_channel_statement_00, payment_channel_statement");
            }
        }
    }

    @Test
    void interruptedLegacyInventoryShardUpgradePreservesOpeningBalances() throws Exception {
        LegacyInventoryShardContract.exercise(url, user, password);
    }

    @Test
    void addsExpirationSchedulingToPopulatedReservationShardsWithoutChangingDeadlines() throws Exception {
        try (var admin = DriverManager.getConnection(url, "root", password); var sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE emall_inventory_05");
            sql.execute("GRANT ALL PRIVILEGES ON emall_inventory_05.* TO 'migration_user'@'%'");
        }
        var plan = new MigrationRunnerProperties();
        String location = "filesystem:" + Path.of("../inventory/src/main/resources/db/migration").toRealPath();
        plan.setService("inventory");
        plan.setDatabaseShardCount(8);
        plan.setShards(List.of(5));
        plan.setDefaultTableShardCount(2);
        plan.setCreatePhysicalTables(true);
        plan.setJdbcUrlTemplate(url.replace("/emall_user", "/{database}"));
        plan.setUsername(user);
        plan.setPassword(password);
        plan.setLocations(List.of(location));
        var target = plan.expandTargets().get(0);
        String jdbc = target.jdbcUrl();
        Flyway.configure().dataSource(jdbc, user, password).locations(location).target("12").load().migrate();
        try (var db = DriverManager.getConnection(jdbc, user, password); var sql = db.createStatement()) {
            sql.execute("CREATE TABLE inventory_reservation_01 LIKE inventory_reservation");
            sql.execute("INSERT INTO inventory_reservation_01 "
                    + "(request_id,sku_id,quantity,status,reason,expires_at,created_at,updated_at) "
                    + "VALUES ('old',81,1,'RESERVED','','2023-01-01',NOW(6),NOW(6))");
            executor.execute(target);
            var schema = PhysicalTableSchema.inspect(db, "inventory_reservation_01");
            assertThat(schema).isEqualTo(PhysicalTableSchema.inspect(db, "inventory_reservation"));
            assertThat(schema.indexes()).containsKey("idx_reservation_due");
            try (var rows = sql.executeQuery("SELECT request_id FROM inventory_reservation_01 "
                    + "WHERE expiration_retry_at IS NULL AND expires_at='2023-01-01' AND status='RESERVED'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("old");
            }
            sql.execute("UPDATE inventory_reservation_01 SET expiration_retry_at='2026-01-01' WHERE request_id='old'");
            executor.execute(target);
            try (var rows = sql.executeQuery("SELECT request_id FROM inventory_reservation_01 WHERE "
                    + "expiration_retry_at='2026-01-01' AND expires_at='2023-01-01'")) {
                assertThat(rows.next()).isTrue();
            }
        }
    }

    @Test
    void upgradesPopulatedV6AndV7UserShardsWithoutInventingErasureReceipts() throws Exception {
        try (var admin = DriverManager.getConnection(url, "root", password); var sql = admin.createStatement()) {
            sql.execute("CREATE DATABASE emall_user_01");
            sql.execute("GRANT ALL PRIVILEGES ON emall_user_01.* TO 'migration_user'@'%'");
        }
        String shardUrl = url.replace("/emall_user", "/emall_user_01");
        String location = "filesystem:" + Path.of("../user/src/main/resources/db/migration").toRealPath();
        var plan = new MigrationRunnerProperties();
        plan.setService("user");
        plan.setDatabaseShardCount(8);
        plan.setShards(List.of(1));
        plan.setDefaultTableShardCount(2);
        plan.setCreatePhysicalTables(true);
        plan.setJdbcUrlTemplate(url.replace("/emall_user", "/{database}"));
        plan.setUsername(user);
        plan.setPassword(password);
        plan.setLocations(List.of(location));
        var target = plan.expandTargets().get(0);
        assertThat(target.jdbcUrl()).isEqualTo(shardUrl);
        try (var db = DriverManager.getConnection(shardUrl, user, password); var sql = db.createStatement()) {
            Flyway.configure().dataSource(shardUrl, user, password).locations(location).target("6").load().migrate();
            sql.execute("CREATE TABLE user_account_00 LIKE user_account");
            String insert = " (user_id,mobile,nickname,status,created_at,updated_at) "
                    + "VALUES (1,'old','old','CLOSED',NOW(6),NOW(6))";
            sql.execute("INSERT INTO user_account_00" + insert);
            Flyway.configure().dataSource(shardUrl, user, password).locations(location).target("7").load().migrate();
            sql.execute("CREATE TABLE user_account_01 LIKE user_account");
            sql.execute("INSERT INTO user_account_01" + insert);
            sql.execute("UPDATE user_account_01 SET release_completed=TRUE WHERE user_id=1");
            sql.execute("INSERT INTO user_account_01 (user_id,mobile,nickname,status,created_at,updated_at,"
                    + "release_lookup_hash,release_due_at) VALUES (2,'pending','pending','CLOSED',NOW(6),NOW(6),"
                    + "REPEAT('a',64),'2024-01-02 00:00:00')");
            executor.execute(target);
            executor.execute(target);
            for (String table : List.of("user_account_00", "user_account_01")) {
                var schema = PhysicalTableSchema.inspect(db, table);
                assertThat(schema).isEqualTo(PhysicalTableSchema.inspect(db, "user_account"));
                try (var row = sql.executeQuery("SELECT release_completed,release_proof,release_claim_token FROM "
                        + table + " WHERE user_id=1")) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getBoolean(1)).isEqualTo(table.endsWith("01"));
                    assertThat(row.getString(2)).isNull();
                    assertThat(row.getString(3)).isNull();
                }
            }
            String pending = "SELECT release_lookup_hash FROM user_account_01 WHERE user_id=2 "
                    + "AND release_due_at='2024-01-02 00:00:00' AND release_completed=FALSE AND release_proof IS NULL";
            try (var row = sql.executeQuery(pending)) {
                assertThat(row.next()).isTrue();
                assertThat(row.getString(1)).isEqualTo("a".repeat(64));
            }
            sql.execute("ALTER TABLE user_account_01 MODIFY release_proof VARCHAR(127) NULL");
            assertThatThrownBy(() -> executor.execute(target)).isInstanceOf(IllegalStateException.class)
                    .hasRootCauseMessage("column drift on user_account_01.release_proof");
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

    @Test
    void logicalMigrationTimesOutOnServerMetadataLockAndCanRecoverAfterInspection(@TempDir Path scripts)
            throws Exception {
        String dbName = "emall_ddl_budget";
        String jdbc = url.replace("/emall_user", "/" + dbName).replace("socketTimeout=10000", "socketTimeout=25000");
        var locations = List.of("filesystem:" + scripts.toAbsolutePath());
        var target = new MigrationTarget("user", "default", 0, dbName, jdbc, user, password, locations,
                "budget_history", "acceptance", "expand", false, false, false, List.of(), MigrationPhase.EXPAND, false,
                "", "", false);
        Files.writeString(scripts.resolve("V1__record_session_budget.sql"), """
                CREATE TABLE ddl_budget_probe (id BIGINT PRIMARY KEY, metadata_seconds BIGINT NOT NULL,
                    row_seconds BIGINT NOT NULL) ENGINE=InnoDB;
                INSERT INTO ddl_budget_probe
                    VALUES (1, @@SESSION.lock_wait_timeout, @@SESSION.innodb_lock_wait_timeout);
                CREATE TABLE ddl_budget_neighbor (id BIGINT PRIMARY KEY) ENGINE=InnoDB;
                """);
        try (var root = DriverManager.getConnection(url, "root", password); var admin = root.createStatement()) {
            admin.execute("CREATE DATABASE emall_ddl_budget");
            admin.execute("GRANT ALL ON emall_ddl_budget.* TO 'migration_user'@'%'");
            executor.execute(target);
            try (var db = DriverManager.getConnection(jdbc, user, password); var writer = db.createStatement()) {
                try (var budget = writer.executeQuery("SELECT metadata_seconds, row_seconds FROM ddl_budget_probe")) {
                    assertThat(budget.next()).isTrue();
                    assertThat(budget.getLong(1)).isEqualTo(10);
                    assertThat(budget.getLong(2)).isEqualTo(10);
                }
                Files.writeString(scripts.resolve("V2__expand_active_table.sql"),
                        "ALTER TABLE ddl_budget_probe ADD COLUMN expanded INT NOT NULL DEFAULT 0, ALGORITHM=INSTANT;");
                db.setAutoCommit(false);
                writer.executeUpdate("UPDATE ddl_budget_probe SET row_seconds=12 WHERE id=1");
                var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
                try {
                    var ddl = worker.submit(() -> executor.execute(target));
                    org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(8)).until(() -> {
                        try (var rows = admin.executeQuery("SELECT COUNT(*) FROM performance_schema.metadata_locks "
                                + "WHERE OBJECT_SCHEMA='emall_ddl_budget' AND OBJECT_NAME='ddl_budget_probe' "
                                + "AND LOCK_STATUS='PENDING'")) {
                            rows.next();
                            return rows.getInt(1) > 0;
                        }
                    });
                    assertThat(admin.executeUpdate("INSERT INTO emall_ddl_budget.ddl_budget_neighbor VALUES (1)"))
                            .isOne();
                    assertThatThrownBy(() -> ddl.get(18, java.util.concurrent.TimeUnit.SECONDS)).satisfies(failure -> {
                        Throwable cause = failure;
                        while (cause.getCause() != null) {
                            cause = cause.getCause();
                        }
                        assertThat(cause).isInstanceOfSatisfying(SQLException.class,
                                sql -> assertThat(sql.getErrorCode()).isEqualTo(1205));
                    });
                } finally {
                    db.rollback();
                    worker.shutdownNow();
                }
                db.setAutoCommit(true);
                try (var column = db.getMetaData().getColumns(dbName, null, "ddl_budget_probe", "expanded")) {
                    assertThat(column.next()).isFalse();
                }
                try (var history =
                        writer.executeQuery("SELECT COUNT(*) FROM budget_history WHERE version='2' AND success=1")) {
                    history.next();
                    assertThat(history.getInt(1)).isZero();
                }
                // The operator verified that the single failed ALTER had no effect before
                // repairing Flyway history.
                Flyway.configure().dataSource(jdbc, user, password).locations(locations.toArray(String[]::new))
                        .table("budget_history").load().repair();
                executor.execute(target);
                executor.execute(target);
                try (var row = writer.executeQuery("SELECT row_seconds, expanded FROM ddl_budget_probe WHERE id=1")) {
                    assertThat(row.next()).isTrue();
                    assertThat(row.getInt(1)).isEqualTo(10);
                    assertThat(row.getInt(2)).isZero();
                }
            }
        }
    }

    @Test
    void approvedHistoryDoesNotRequireContractPrivilegesForTheNextExpand(@TempDir Path scripts) throws Exception {
        Files.writeString(scripts.resolve("V1__create.sql"), """
                CREATE TABLE policy_probe(id BIGINT PRIMARY KEY, legacy INT);
                INSERT INTO policy_probe VALUES (1, 1);
                """);
        var past = scripts.resolve("V2__remove_legacy.sql");
        Files.writeString(past, "ALTER TABLE policy_probe DROP COLUMN legacy;");
        String existing = "emall_policy_applied";
        String fresh = "emall_policy_fresh";
        try (var root = DriverManager.getConnection(url, "root", password); var sql = root.createStatement()) {
            for (var db : List.of(existing, fresh)) {
                sql.execute("CREATE DATABASE " + db);
                sql.execute("GRANT ALL ON " + db + ".* TO 'migration_user'@'%'");
            }
            var expand = policyTarget(existing, scripts, false);
            executor.execute(policyTarget(existing, scripts, true));
            Files.writeString(scripts.resolve("V3__expand.sql"),
                    "ALTER TABLE policy_probe ADD COLUMN label INT DEFAULT 7;");
            var pending = scripts.resolve("V4__drop.sql");
            Files.writeString(pending, "ALTER TABLE policy_probe DROP COLUMN label;");
            assertThatThrownBy(() -> executor.execute(expand)).hasMessageContaining("V4__drop.sql");
            try (var rows =
                    sql.executeQuery("SELECT COUNT(*) FROM emall_policy_applied.policy_history WHERE version='3'")) {
                rows.next();
                assertThat(rows.getInt(1)).isZero();
            }
            Files.delete(pending);
            executor.execute(expand);
            executor.execute(expand);
            try (var rows = sql.executeQuery("SELECT label FROM emall_policy_applied.policy_probe WHERE id=1")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getInt(1)).isEqualTo(7);
            }
            assertThatThrownBy(() -> executor.execute(policyTarget(fresh, scripts, false)))
                    .hasMessageContaining("V2__remove_legacy.sql");
            try (var rows = root.getMetaData().getTables(fresh, null, "policy_probe", new String[]{"TABLE"})) {
                assertThat(rows.next()).isFalse();
            }
            Files.writeString(past, "ALTER TABLE policy_probe DROP COLUMN id;");
            assertThatThrownBy(() -> executor.execute(expand)).hasMessageContaining("checksum mismatch");
        }
    }

    private MigrationTarget policyTarget(String db, Path scripts, boolean approved) {
        return new MigrationTarget("user", "default", 0, db, url.replace("/emall_user", "/" + db), user, password,
                List.of("filesystem:" + scripts), "policy_history", "acceptance", "policy", false, false, false,
                List.of(), approved ? MigrationPhase.CONTRACT : MigrationPhase.EXPAND, approved,
                approved ? "2.0.0" : "", approved ? "CHG-202" : "", false);
    }

    private MigrationTarget target(String jdbcUrl, String username, String password, List<String> locations,
            String historyTable, boolean createPhysicalTables) {
        return new MigrationTarget("user", "default", 0, "emall_user", jdbcUrl, username, password, locations,
                historyTable, "integration-test", "it-batch", false, false, createPhysicalTables,
                createPhysicalTables
                        ? List.of(new PhysicalTableRule("user_account", "user_account", 2, "cell-a"))
                        : List.of(),
                MigrationPhase.EXPAND, false, "", "", false);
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

}
