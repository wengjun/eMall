package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.MySqlContractDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class CoreFlywaySchemaIT {
    private static final Path REPOSITORY_ROOT = Path.of("..").toAbsolutePath().normalize();
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Test
    void shouldApplyAllServiceFlywayMigrationsOnMysql() {
        JdbcTemplate admin = new JdbcTemplate(dataSource("emall_contract"));
        var targets = schemaTargets();
        assertThat(targets).isNotEmpty();

        for (SchemaTarget schema : targets) {
            admin.execute("create database if not exists " + schema.databaseName());
            MigrateResult result = Flyway.configure().dataSource(dataSource(schema.databaseName()))
                    .locations("filesystem:" + migrationPath(schema.moduleName())).load().migrate();

            assertThat(result.migrationsExecuted).isEqualTo(schema.expectedMigrations());
            assertThat(appliedMigrationCount(schema.databaseName())).isEqualTo(schema.expectedMigrations());
        }
    }

    private int appliedMigrationCount(String databaseName) {
        JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource(databaseName));
        Integer count = jdbcTemplate.queryForObject("""
                select count(*)
                from flyway_schema_history
                where success = true and type = 'SQL'
                """, Integer.class);
        return count == null ? 0 : count;
    }

    private String migrationPath(String moduleName) {
        return REPOSITORY_ROOT.resolve(moduleName).resolve("src/main/resources/db/migration").toString();
    }

    private DataSource dataSource(String databaseName) {
        var source = MYSQL.dataSource();
        String url = source.getUrl().replace("/emall_contract", "/" + databaseName);
        return new DriverManagerDataSource(url, "root", source.getPassword());
    }

    private List<SchemaTarget> schemaTargets() {
        try (Stream<Path> modules = Files.list(REPOSITORY_ROOT)) {
            return modules.filter(path -> Files.isDirectory(path.resolve("src/main/resources/db/migration")))
                    .map(this::schemaTarget).sorted(Comparator.comparing(SchemaTarget::moduleName)).toList();
        } catch (IOException ex) {
            throw new IllegalStateException("failed to discover Flyway migration targets", ex);
        }
    }

    private SchemaTarget schemaTarget(Path modulePath) {
        String moduleName = modulePath.getFileName().toString();
        Path migrationDirectory = modulePath.resolve("src/main/resources/db/migration");
        try (Stream<Path> migrations = Files.list(migrationDirectory)) {
            int migrationCount = Math.toIntExact(
                    migrations.filter(path -> path.getFileName().toString().matches("V\\d+__.*\\.sql")).count());
            return new SchemaTarget("emall_" + moduleName.replace('-', '_') + "_it", moduleName, migrationCount);
        } catch (IOException ex) {
            throw new IllegalStateException("failed to count Flyway migrations for " + moduleName, ex);
        }
    }

    private record SchemaTarget(String databaseName, String moduleName, int expectedMigrations) {
    }
}
