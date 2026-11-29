package com.emall.testsupport;

import java.nio.file.Path;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.MySQLContainer;

/**
 * Starts one disposable MySQL server for a database contract, never a
 * developer's database.
 */
public final class MySqlContractDatabase implements ExecutionCondition, BeforeAllCallback, AfterAllCallback {
    enum Backend {
        NATIVE,
        DOCKER,
        UNAVAILABLE
    }

    private final Supplier<Path> work;
    private final boolean migrate;
    private final String home = System.getProperty("emall.mysql.home", "");
    private final Backend backend;
    private AutoCloseable server;
    private DriverManagerDataSource dataSource;

    public MySqlContractDatabase(Supplier<Path> work, boolean migrate) {
        this.work = work;
        this.migrate = migrate;
        backend = select(Boolean.getBoolean("emall.integration.require-docker"), home,
                () -> DockerClientFactory.instance().isDockerAvailable());
    }

    static Backend select(boolean requireDocker, String home, BooleanSupplier dockerAvailable) {
        if (requireDocker) {
            return Backend.DOCKER;
        }
        if (!home.isBlank()) {
            return Backend.NATIVE;
        }
        return dockerAvailable.getAsBoolean() ? Backend.DOCKER : Backend.UNAVAILABLE;
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        return backend == Backend.UNAVAILABLE
                ? ConditionEvaluationResult.disabled("No Docker or isolated MySQL installation")
                : ConditionEvaluationResult.enabled("MySQL contract backend: " + backend);
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        try {
            String schema = "emall_contract";
            String username = "contract_user";
            if (backend == Backend.NATIVE) {
                var db = new LocalMySql(Path.of(home), work.get(), schema, username);
                server = db;
                db.start();
                dataSource = new DriverManagerDataSource(db.url(), username, db.password());
            } else {
                var db = new MySQLContainer<>("mysql:8.4").withDatabaseName(schema).withUsername(username);
                server = db;
                db.start();
                dataSource = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
            }
            if (migrate) {
                Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
            }
        } catch (Exception failure) {
            try {
                close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    public DriverManagerDataSource dataSource() {
        return java.util.Objects.requireNonNull(dataSource, "MySQL contract server is not running");
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        close();
    }

    private void close() throws Exception {
        var active = server;
        server = null;
        dataSource = null;
        if (active != null) {
            active.close();
        }
    }
}
