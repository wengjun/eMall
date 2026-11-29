package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

class MigrationRunnerPropertiesTest {
    @Test
    void expandsOnlyOneServiceAndPlansCanaryBeforeBoundedBatches() {
        MigrationRunnerProperties properties = validProperties("order");
        properties.setRegion("cn-east");
        properties.setDatabaseShardCount(8);
        properties.setShards(List.of(7, 0, 3, 2, 1, 6, 5, 4));
        properties.setCanaryShardCount(1);
        properties.setBatchSize(3);

        List<List<MigrationTarget>> batches = properties.planBatches();

        assertThat(batches).hasSize(4);
        assertThat(batches.get(0)).extracting(MigrationTarget::shard).containsExactly(0);
        assertThat(batches.get(1)).extracting(MigrationTarget::shard).containsExactly(1, 2, 3);
        assertThat(batches.get(2)).extracting(MigrationTarget::shard).containsExactly(4, 5, 6);
        assertThat(batches.get(3)).extracting(MigrationTarget::shard).containsExactly(7);
        assertThat(batches.stream().flatMap(List::stream)).allSatisfy(target -> {
            assertThat(target.service()).isEqualTo("order");
            assertThat(target.region()).isEqualTo("cn-east");
            assertThat(target.jdbcUrl()).contains("/emall_order_%02d".formatted(target.shard()));
        });
    }

    @Test
    void usesUnsuffixedDatabaseForAnUnshardedService() {
        MigrationRunnerProperties properties = validProperties("routing");

        assertThat(properties.expandTargets()).singleElement().satisfies(target -> {
            assertThat(target.database()).isEqualTo("emall_routing");
            assertThat(target.jdbcUrl()).contains("/emall_routing?");
        });
    }

    @Test
    void rejectsJdbcUrlThatEscapesTheServiceDatabaseBoundary() {
        MigrationRunnerProperties properties = validProperties("order");
        properties.setJdbcUrlTemplate("jdbc:mysql://mysql:3306/emall_payment?serverTimezone=UTC");

        assertThatThrownBy(properties::expandTargets).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("planned database: emall_order");
    }

    @Test
    void shardZeroCanaryUsesTheFullTopologyEvenWhenItRunsAlone() {
        MigrationRunnerProperties properties = validProperties("order");
        properties.setDatabaseShardCount(16);
        assertThat(properties.expandTargets()).singleElement().satisfies(target -> {
            assertThat(target.database()).isEqualTo("emall_order_00");
            assertThat(target.jdbcUrl()).contains("/emall_order_00?");
        });
        properties.setJdbcUrlTemplate("jdbc:mysql://mysql/emall_order_01");
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("planned database: emall_order_00");
        properties.setShards(List.of(0, 0));
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("duplicate indexes");
        properties.setShards(List.of(16));
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("outside the physical topology");
        properties.setDatabaseShardCount(0);
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("database-shard-count");
    }

    @Test
    void usesTheOutboxLayoutIndependentlyOfBusinessTableCounts() {
        for (String service : List.of("order", "product")) {
            MigrationRunnerProperties properties = validProperties(service);
            properties.setDefaultTableShardCount(8);
            properties.setOutboxTableShardCount(32);
            var rules = properties.expandTargets().get(0).physicalTables();
            assertThat(rules).filteredOn(rule -> rule.sourceTable().equals("outbox_event")).singleElement()
                    .satisfies(rule -> assertThat(rule.tableShardCount()).isEqualTo(32));
            assertThat(rules).filteredOn(rule -> !rule.sourceTable().equals("outbox_event")).isNotEmpty()
                    .allSatisfy(rule -> assertThat(rule.tableShardCount()).isEqualTo(8));
        }
    }

    @Test
    void rejectsDatabaseCreationAndMissingServiceCredentials() {
        MigrationRunnerProperties properties = validProperties("order");
        properties.setJdbcUrlTemplate(
                "jdbc:mysql://mysql:3306/{database}?serverTimezone=UTC&createDatabaseIfNotExist=true");
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("cannot create databases");

        properties.setJdbcUrlTemplate("jdbc:mysql://mysql:3306/{database}?serverTimezone=UTC");
        properties.setPassword("");
        assertThatThrownBy(properties::expandTargets).hasMessageContaining("service-scoped migration username");
    }

    @Test
    void configuresPhysicalTablesOnlyForTheSelectedService() {
        MigrationRunnerProperties properties = validProperties("payment");
        properties.setCreatePhysicalTables(true);
        properties.setDefaultTableShardCount(16);
        properties.setCellId("cell-b");

        MigrationTarget target = properties.expandTargets().get(0);

        assertThat(target.physicalTables()).extracting(PhysicalTableRule::tablePrefix).containsExactly("payment_order",
                "payment_ledger_entry", "payment_channel_statement", "payment_reconciliation_record");
        assertThat(target.physicalTables()).allSatisfy(rule -> {
            assertThat(rule.tableShardCount()).isEqualTo(16);
            assertThat(rule.cellId()).isEqualTo("cell-b");
        });
    }

    @Test
    void requiresExplicitOfflineInventoryScopeAndAnApproval() {
        var plan = validProperties("inventory");
        assertThat(plan.expandTargets().get(0).inventoryV9WritersDrained()).isFalse();
        plan.setInventoryV9WritersDrained(true);
        plan.setCreatePhysicalTables(true);
        assertThatThrownBy(plan::expandTargets).hasMessageContaining("approval reference");
        plan.setApprovalReference("change-81");
        assertThat(plan.expandTargets().get(0).inventoryV9WritersDrained()).isTrue();
        plan.setDefaultTableShardCount(1);
        assertThatThrownBy(plan::expandTargets).hasMessageContaining("physical tables");
        plan.setDefaultTableShardCount(2);
        plan.setCreatePhysicalTables(false);
        assertThatThrownBy(plan::expandTargets).hasMessageContaining("physical tables");
        plan.setCreatePhysicalTables(true);
        plan.setService("order");
        assertThatThrownBy(plan::expandTargets).hasMessageContaining("requires inventory");
    }

    @Test
    void validatesBatchSafetyLimits() {
        MigrationRunnerProperties properties = validProperties("order");
        properties.setBatchTimeout(Duration.ZERO);

        assertThatThrownBy(properties::planBatches).hasMessageContaining("batch-timeout");
    }

    private MigrationRunnerProperties validProperties(String service) {
        MigrationRunnerProperties properties = new MigrationRunnerProperties();
        properties.setService(service);
        properties.setDatabaseShardCount(1);
        properties.setJdbcUrlTemplate("jdbc:mysql://mysql:3306/{database}?serverTimezone=UTC");
        properties.setUsername(service.replace('-', '_') + "_migration");
        properties.setPassword("secret");
        properties.setLocations(List.of("filesystem:/app/migrations"));
        return properties;
    }
}
