package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.MigrationVersion;
import org.flywaydb.core.api.callback.Context;
import org.flywaydb.core.api.callback.Event;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MigrationScriptSafetyValidatorTest {
    @TempDir
    Path migrationDirectory;

    private final MigrationScriptSafetyValidator validator = new MigrationScriptSafetyValidator();

    @Test
    void allowsBackwardCompatibleExpandMigration() throws IOException {
        Files.writeString(migrationDirectory.resolve("V1__expand.sql"),
                "ALTER TABLE customer ADD COLUMN nickname VARCHAR(64) NULL;");

        assertThatCode(() -> validator.validate(target(MigrationPhase.EXPAND, false, "", "")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsDestructiveDdlDuringExpandPhase() throws IOException {
        Files.writeString(migrationDirectory.resolve("V2__drop.sql"), "ALTER TABLE customer DROP COLUMN nickname;");

        assertThatThrownBy(() -> validator.validate(target(MigrationPhase.EXPAND, false, "", "")))
                .hasMessageContaining("expand migration contains destructive DDL");
    }

    @Test
    void requiresCompatibilityAndApprovalGatesForContractPhase() throws IOException {
        Files.writeString(migrationDirectory.resolve("V3__contract.sql"), "DROP TABLE legacy_customer;");

        assertThatThrownBy(() -> validator.validate(target(MigrationPhase.CONTRACT, true, "", "CHG-123")))
                .hasMessageContaining("minimum compatible version");
        assertThatCode(() -> validator.validate(target(MigrationPhase.CONTRACT, true, "2.4.0", "CHG-123")))
                .doesNotThrowAnyException();
    }

    @Test
    void rejectsDestructiveCallbacksBeforeAskingFlywayForHistory() throws Exception {
        Files.writeString(migrationDirectory.resolve("beforeInfo.sql"), "DROP TABLE legacy_customer;");
        var policy = validator.inspect(target(MigrationPhase.EXPAND, false, "", ""));
        assertThatThrownBy(policy::beforeHistoryLookup).hasMessageContaining("beforeInfo.sql");
    }

    @Test
    void rechecksTheActualExecutionEvenWhenPreflightSawAnAppliedVersion() throws Exception {
        String name = "V2__contract.sql";
        Files.writeString(migrationDirectory.resolve(name), "DROP TABLE legacy_customer;");
        var policy = validator.inspect(target(MigrationPhase.EXPAND, false, "", ""));
        var info = mock(MigrationInfo.class);
        when(info.getVersion()).thenReturn(MigrationVersion.fromVersion("2"));
        when(info.getInstalledRank()).thenReturn(2);
        when(info.getChecksum()).thenReturn(100);
        when(info.getState()).thenReturn(MigrationState.SUCCESS);
        when(info.getScript()).thenReturn("a/" + name);
        assertThatCode(() -> policy.beforeMigrate(new MigrationInfo[]{info})).doesNotThrowAnyException();
        var context = mock(Context.class);
        when(context.getMigrationInfo()).thenReturn(info);
        assertThatThrownBy(() -> policy.handle(Event.BEFORE_EACH_MIGRATE, context)).hasMessageContaining(name);
        for (var state : List.of(MigrationState.BASELINE, MigrationState.FAILED, MigrationState.MISSING_SUCCESS)) {
            when(info.getState()).thenReturn(state);
            assertThatThrownBy(() -> policy.beforeMigrate(new MigrationInfo[]{info})).hasMessageContaining(name);
        }
    }

    @Test
    void rejectsAmbiguousOrChangedAssets() throws Exception {
        String name = "V3__expand.sql";
        Path script = migrationDirectory.resolve(name);
        Files.writeString(script, "SELECT 1;");
        var target = target(MigrationPhase.EXPAND, false, "", "");
        var policy = validator.inspect(target);
        var info = mock(MigrationInfo.class);
        when(info.getScript()).thenReturn(name);
        var context = mock(Context.class);
        when(context.getMigrationInfo()).thenReturn(info);
        Files.writeString(script, "SELECT 2;");
        assertThatThrownBy(() -> policy.handle(Event.BEFORE_EACH_MIGRATE, context)).hasMessageContaining("changed");
        Files.writeString(Files.createDirectory(migrationDirectory.resolve("nested")).resolve(name), "SELECT 3;");
        assertThatThrownBy(() -> validator.inspect(target)).hasMessageContaining("ambiguous");
    }

    private MigrationTarget target(MigrationPhase phase, boolean allowDestructive, String minimumVersion,
            String approval) {
        return new MigrationTarget("user", "default", 0, "emall_user", "jdbc:mysql://mysql:3306/emall_user",
                "user_migration", "secret", List.of("filesystem:" + migrationDirectory), "flyway_schema_history",
                "test", "batch-1", false, false, false, List.of(), phase, allowDestructive, minimumVersion, approval,
                false);
    }
}
