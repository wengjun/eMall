package com.emall.migration;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class MigrationTargetExecutor {
    private static final String LOCK_BUDGET = "SET SESSION lock_wait_timeout=10, SESSION innodb_lock_wait_timeout=10";
    private static final Logger log = LoggerFactory.getLogger(MigrationTargetExecutor.class);
    private final MigrationScriptSafetyValidator safetyValidator = new MigrationScriptSafetyValidator();

    public void execute(MigrationTarget target) {
        var policy = safetyValidator.inspect(target);
        if (target.dryRun()) {
            policy.offline();
            log.info("Dry-run migration service={} region={} shard={} database={} batchId={} locations={} jdbcUrl={}",
                    target.service(), target.region(), target.shard(), target.database(), target.batchId(),
                    target.locations(), maskJdbcUrl(target.jdbcUrl()));
            return;
        }
        policy.beforeHistoryLookup();
        FluentConfiguration configuration = Flyway.configure()
                .dataSource(target.jdbcUrl(), target.username(), target.password()).initSql(LOCK_BUDGET)
                .locations(target.locations().toArray(String[]::new)).failOnMissingLocations(true)
                .validateMigrationNaming(true).validateOnMigrate(true).cleanDisabled(true).callbacks(policy)
                .table(target.historyTable()).baselineOnMigrate(target.baselineOnMigrate())
                .placeholders(Map.of("service", target.service(), "region", target.region(), "shard",
                        Integer.toString(target.shard()), "operator", target.operator()));
        Flyway flyway = configuration.load();
        var history = flyway.info().all();
        if (history.length == 0) {
            throw new IllegalStateException("no migrations found for service " + target.service());
        }
        policy.beforeMigrate(history);
        MigrationDeadline.check();
        var result = flyway.migrate();
        MigrationDeadline.check();
        createPhysicalTables(target);
        log.info("Migration completed service={} region={} shard={} database={} batchId={} executed={} targetSchema={}",
                target.service(), target.region(), target.shard(), target.database(), target.batchId(),
                result.migrationsExecuted, result.schemaName);
    }

    private void createPhysicalTables(MigrationTarget target) {
        if (!target.createPhysicalTables() || target.physicalTables().isEmpty()) {
            return;
        }
        try (Connection connection =
                DriverManager.getConnection(target.jdbcUrl(), target.username(), target.password());
                Statement statement = connection.createStatement()) {
            statement.execute(LOCK_BUDGET);
            if (target.inventoryV9WritersDrained()) {
                log.info("Starting offline inventory conversion database={} approval={}", target.database(),
                        target.approvalReference());
                InventoryV9Upgrade.run(connection, target.physicalTables());
            }
            for (PhysicalTableRule rule : target.physicalTables()) {
                var schema = PhysicalTableSchema.inspect(connection, rule.sourceTable());
                for (int index = 0; index < rule.tableShardCount(); index++) {
                    MigrationDeadline.check();
                    String tableName = rule.tableName(index);
                    if (rule.sourceTable().equals(tableName)) {
                        if (schema.columns().isEmpty()) {
                            throw new SQLException("missing logical table " + tableName);
                        }
                        continue;
                    }
                    schema.ensure(connection, rule.sourceTable(), tableName);
                    log.info("Ensured physical table service={} region={} shard={} table={} source={}",
                            target.service(), target.region(), target.shard(), tableName, rule.sourceTable());
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("failed to create physical sharding tables for " + target.service(), ex);
        }
    }

    private String maskJdbcUrl(String jdbcUrl) {
        int queryStart = jdbcUrl.indexOf('?');
        return queryStart < 0 ? jdbcUrl : jdbcUrl.substring(0, queryStart);
    }
}
