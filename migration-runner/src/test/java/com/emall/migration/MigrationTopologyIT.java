package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

class MigrationTopologyIT {
    @Test
    void executableArtifactDoesNotBundleServiceScripts() throws IOException {
        try (var jar = new JarFile(System.getProperty("emall.migration.jar"))) {
            var manifest = jar.getManifest().getMainAttributes();
            assertThat(manifest.getValue("Main-Class")).isNotBlank();
            assertThat(manifest.getValue("Start-Class")).isEqualTo(MigrationRunnerApplication.class.getName());
            assertThat(jar.stream().map(JarEntry::getName))
                    .noneMatch(name -> name.endsWith(".sql") || name.startsWith("BOOT-INF/classes/migrations/")
                            || name.startsWith("BOOT-INF/classes/db/migration/"));
        }
    }

    @Test
    void bindsDeploymentInputsBeforeRunningAnIsolatedCanaryWithoutOpeningADatabase() {
        try (var context = new SpringApplicationBuilder(MigrationRunnerApplication.class).run(
                "--EMALL_MIGRATION_SERVICE=order", "--EMALL_MIGRATION_DATABASE_SHARD_COUNT=8",
                "--EMALL_MIGRATION_SHARDS=0", "--EMALL_MIGRATION_DRY_RUN=true",
                "--EMALL_MIGRATION_JDBC_URL_TEMPLATE=jdbc:mysql://unused/{database}", "--EMALL_TABLE_SHARD_COUNT=4",
                "--EMALL_OUTBOX_TABLE_SHARD_COUNT=16", "--EMALL_CELL_ID=cell-b")) {
            var target = context.getBean(MigrationRunnerProperties.class).expandTargets().get(0);
            assertThat(target.jdbcUrl()).isEqualTo("jdbc:mysql://unused/emall_order_00");
            assertThat(target.physicalTables()).contains(
                    new PhysicalTableRule("outbox_event", "outbox_event", 16, "cell-b"),
                    new PhysicalTableRule("order_record", "order_record", 4, "cell-b"));
        }
    }
}
