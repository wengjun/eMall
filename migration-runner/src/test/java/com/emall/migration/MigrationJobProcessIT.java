package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.emall.testsupport.MySqlContractDatabase;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.io.FileSystemResource;

class MigrationJobProcessIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    private static final String ACCOUNT = "payment_migration";
    private static final String PASSWORD = "payment-test-only";
    private static final String APPROVAL = "migration.overrides.payment.contract.";

    @Test
    void runsThePackagedJarWithThePaymentJobEnvironment() throws Exception {
        var expand = render(false);
        var contract = render(true);
        var source = MYSQL.dataSource();
        try (var root = DriverManager.getConnection(source.getUrl(), "root", source.getPassword());
                var admin = root.createStatement()) {
            admin.execute("CREATE USER '" + ACCOUNT + "'@'%' IDENTIFIED BY '" + PASSWORD + "'");
            for (String shard : new String[]{"00", "01"}) {
                admin.execute("CREATE DATABASE emall_payment_" + shard);
                admin.execute("GRANT SELECT, INSERT, UPDATE, DELETE, CREATE, ALTER, INDEX ON " + "`emall\\_payment\\_"
                        + shard + "`.* TO '" + ACCOUNT + "'@'%'");
            }
            assertThat(runJar(expand, false)).contains("expand migration contains destructive DDL");
            assertThat(runJar(contract, true)).contains("phase=CONTRACT",
                    "Completed migration batch service=payment batch=2/2");
            String replay = runJar(expand, true);
            assertThat(replay).contains("phase=EXPAND", "Completed migration batch service=payment batch=2/2");
            for (String shard : new String[]{"00", "01"}) {
                assertThat(replay.lines()).anyMatch(
                        line -> line.contains("database=emall_payment_" + shard + " ") && line.contains("executed=0 "));
                try (var rows = admin.executeQuery("SELECT COUNT(*) FROM emall_payment_" + shard
                        + ".flyway_schema_history WHERE version='6' AND success=1")) {
                    assertThat(rows.next()).isTrue();
                    assertThat(rows.getInt(1)).isEqualTo(1);
                }
            }
        }
    }

    private Path render(boolean approved) throws Exception {
        var helm = System.getenv().getOrDefault("EMALL_HELM_EXECUTABLE", "helm");
        var manifest = work.resolve(approved ? "contract.yaml" : "expand.yaml");
        var builder = new ProcessBuilder(helm, "template", "emall", "../ops/helm/emall", "--namespace", "emall",
                "--show-only", "templates/migration-job.yaml", "--set-string",
                "global.env.EMALL_DB_SHARD_COUNT=2,migration.shardedShards=0\\,1,global.env.EMALL_TABLE_SHARD_COUNT=2,"
                        + "global.env.EMALL_OUTBOX_TABLE_SHARD_COUNT=2,migration.pauseBetweenBatches=0s");
        if (approved) {
            builder.command().add("--set");
            builder.command().add(APPROVAL + "allowDestructiveChanges=true," + APPROVAL
                    + "minimumCompatibleVersion=empty," + APPROVAL + "approvalReference=IT-42");
        }
        Process process;
        try {
            process = builder.redirectOutput(manifest.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        } catch (IOException e) {
            assumeTrue(Boolean.parseBoolean(System.getenv("EMALL_INTEGRATION_REQUIRE_HELM"))
                    || System.getenv("EMALL_HELM_EXECUTABLE") != null, "Helm unavailable");
            throw e;
        }
        assertThat(exitCode(process)).isZero();
        return manifest;
    }

    private String runJar(Path manifest, boolean success) throws Exception {
        var job = new YamlPropertySourceLoader().load("jobs", new FileSystemResource(manifest)).stream()
                .filter(s -> s.getProperty("metadata.name").toString().startsWith("payment-migration-")).findFirst()
                .orElseThrow();
        var java = Path.of(System.getProperty("java.home"), "bin", "java");
        var builder = new ProcessBuilder(java.toString(), "-jar", System.getProperty("emall.migration.jar"));
        var env = builder.environment();
        env.keySet().removeIf(k -> k.startsWith("EMALL_") || k.startsWith("SPRING_"));
        var secrets = Map.of("EMALL_MIGRATION_DB_USERNAME", ACCOUNT, "EMALL_MIGRATION_DB_PASSWORD", PASSWORD);
        for (int i = 0;; i++) {
            String prefix = "spec.template.spec.containers[0].env[" + i + "].";
            var name = job.getProperty(prefix + "name");
            if (name == null) {
                break;
            }
            var secret = job.getProperty(prefix + "valueFrom.secretKeyRef.key");
            env.put(name.toString(),
                    secret == null ? job.getProperty(prefix + "value").toString() : secrets.get(secret));
        }
        // Use the disposable MySQL instance and the image's source scripts.
        env.put("EMALL_MIGRATION_JDBC_URL_TEMPLATE",
                MYSQL.dataSource().getUrl().replace("/emall_contract", "/{database}"));
        env.put("EMALL_MIGRATION_LOCATIONS",
                "filesystem:" + Path.of("../payment/src/main/resources/db/migration").toAbsolutePath().normalize());
        Path log = Files.createTempFile(work, "runner-", ".log");
        int exit = exitCode(
                builder.directory(work.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start());
        String output = Files.readString(log);
        assertThat(output).doesNotContain(PASSWORD);
        assertThat(exit == 0).as("Migration process output: %s", output).isEqualTo(success);
        return output;
    }

    private int exitCode(Process process) throws InterruptedException {
        try {
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).as("process completed").isTrue();
            return process.exitValue();
        } finally {
            process.destroyForcibly();
        }
    }
}
