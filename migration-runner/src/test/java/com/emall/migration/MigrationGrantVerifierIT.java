package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

class MigrationGrantVerifierIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    private static final String PRIVILEGES = "SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX";

    @Test
    void verifiesEveryDatabaseBeforeCanaryAndRunsWithOnlyServicePrivileges() throws Exception {
        var values = new FileSystemResource("../ops/helm/emall/values.yaml");
        var chart = new YamlPropertySourceLoader().load("chart", values).get(0);
        int count = Integer.parseInt(chart.getProperty("global.env.EMALL_DB_SHARD_COUNT").toString());
        var plans = new ArrayList<MigrationRunnerProperties>();
        var source = MYSQL.dataSource();
        try (var root = DriverManager.getConnection(source.getUrl(), "root", source.getPassword());
                var admin = root.createStatement()) {
            for (String service : MigrationRunnerProperties.SUPPORTED_SERVICES) {
                var plan = plan(service, service.equals("routing") ? 1 : count);
                plans.add(plan);
                admin.execute("CREATE USER '" + plan.getUsername() + "'@'%' IDENTIFIED BY 'test-migration-only'");
                for (var target : plan.expandTargets()) {
                    admin.execute("CREATE DATABASE " + target.database());
                    grant(admin, target);
                }
            }
            var inventory = plans.stream().filter(p -> p.getService().equals("inventory")).findFirst().orElseThrow();
            var canary = inventory.expandTargets().get(0);
            admin.execute("REVOKE CREATE TEMPORARY TABLES ON " + scope(canary) + " FROM 'inventory_migration'@'%'");
            inventory.setInventoryV9WritersDrained(true);
            inventory.setApprovalReference("IT-INVENTORY");
            assertThatThrownBy(() -> migrate(inventory)).hasMessageContaining("missing temporary table privilege");
            assertNoTables(admin, canary);
            inventory.setInventoryV9WritersDrained(false);
            inventory.setApprovalReference("");
            grant(admin, canary);

            var order = plans.stream().filter(p -> p.getService().equals("order")).findFirst().orElseThrow();
            var targets = order.expandTargets();
            var last = targets.get(targets.size() - 1);
            admin.execute("REVOKE ALTER ON " + scope(last) + " FROM 'order_migration'@'%'");
            assertThatThrownBy(() -> migrate(order)).hasMessageContaining("missing migration privileges");
            assertNoTables(admin, targets.get(0));
            grant(admin, last);
            admin.execute("GRANT SELECT ON `emall\\_routing`.* TO 'order_migration'@'%'");
            assertThatThrownBy(() -> migrate(order)).hasMessageContaining("outside the service topology");
            assertNoTables(admin, targets.get(0));
            admin.execute("REVOKE SELECT ON `emall\\_routing`.* FROM 'order_migration'@'%'");

            var all = plans.stream().flatMap(p -> p.expandTargets().stream()).toList();
            assertThat(all).hasSize(4 * count + 1);
            for (var plan : plans) {
                migrate(plan);
                if (plan.getService().equals("payment")) {
                    plan.setPhase(MigrationPhase.EXPAND);
                    plan.setAllowDestructiveChanges(false);
                    plan.setMinimumCompatibleVersion("");
                    plan.setApprovalReference("");
                    migrate(plan);
                }
                var first = plan.expandTargets().get(0);
                try (var account = DriverManager.getConnection(first.jdbcUrl(), first.username(), first.password());
                        var sql = account.createStatement()) {
                    for (var target : all) {
                        if (target.service().equals(plan.getService())) {
                            sql.execute("USE " + target.database());
                            try (var history = sql.executeQuery(
                                    "SELECT COUNT(*) FROM flyway_schema_history " + "WHERE success=1 AND type='SQL'")) {
                                assertThat(history.next()).isTrue();
                                assertThat(history.getInt(1)).as(target.database()).isPositive();
                            }
                        } else {
                            assertThatThrownBy(() -> sql.execute("USE " + target.database()))
                                    .as("%s cannot use %s", plan.getService(), target.database())
                                    .isInstanceOfSatisfying(SQLException.class,
                                            e -> assertThat(e.getErrorCode()).isEqualTo(1044));
                        }
                    }
                }
            }
        }
    }

    private static MigrationRunnerProperties plan(String service, int count) {
        var plan = new MigrationRunnerProperties();
        plan.setService(service);
        plan.setDatabaseShardCount(count);
        plan.setShards(IntStream.range(0, count).boxed().toList());
        plan.setUsername(service + "_migration");
        plan.setPassword("test-migration-only");
        plan.setJdbcUrlTemplate(MYSQL.dataSource().getUrl().replace("/emall_contract", "/{database}"));
        plan.setLocations(List.of("filesystem:"
                + Path.of("..", service, "src/main/resources/db/migration").toAbsolutePath().normalize()));
        plan.setCreatePhysicalTables(count > 1);
        plan.setDefaultTableShardCount(2);
        plan.setOutboxTableShardCount(2);
        if (service.equals("payment")) {
            // Payment V6 replaces unique indexes when bootstrapping an empty database.
            plan.setPhase(MigrationPhase.CONTRACT);
            plan.setAllowDestructiveChanges(true);
            plan.setMinimumCompatibleVersion("empty-database");
            plan.setApprovalReference("IT-EMPTY-PAYMENT");
        }
        return plan;
    }

    private static void migrate(MigrationRunnerProperties plan) throws InterruptedException {
        new MigrationRunnerApplication(plan, new MigrationBatchExecutor(new MigrationTargetExecutor())).run();
    }

    private static void grant(Statement sql, MigrationTarget target) throws SQLException {
        String extra = target.service().equals("inventory") ? ", CREATE TEMPORARY TABLES" : "";
        sql.execute("GRANT " + PRIVILEGES + extra + " ON " + scope(target) + " TO '" + target.username() + "'@'%'");
    }

    private static String scope(MigrationTarget target) {
        return "`" + target.database().replace("_", "\\_") + "`.*";
    }

    private static void assertNoTables(Statement sql, MigrationTarget target) throws SQLException {
        try (var rows = sql.executeQuery("SHOW TABLES FROM " + target.database())) {
            assertThat(rows.next()).isFalse();
        }
    }
}
