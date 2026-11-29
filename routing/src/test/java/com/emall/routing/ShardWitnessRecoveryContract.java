package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.HttpVirtualShardPlacementProvider;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardAccessMode;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.sharding.StaticVirtualShardPlacementProvider;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;

abstract class ShardWitnessRecoveryContract {
    @Autowired
    private VirtualShardMigrationService service;
    @Autowired
    private JdbcTemplate directory;
    @Autowired
    private PlatformTransactionManager transactions;
    @Autowired
    private com.fasterxml.jackson.databind.ObjectMapper json;
    @org.springframework.beans.factory.annotation.Value("${emall.routing.witness.url}")
    private String witnessUrl;
    @org.springframework.beans.factory.annotation.Value("${emall.routing.witness.username:}")
    private String witnessUser;
    @org.springframework.beans.factory.annotation.Value("${emall.routing.witness.password:}")
    private String witnessPassword;
    @LocalServerPort
    private int port;

    @Test
    void missingOrRolledBackDirectoryNeverAuthorizesStaticWritesAfterRestart() {
        String ns = "lost";
        var original = cold().resolve(ns, 17, ShardAccessMode.WRITE).primary();
        var preparing = service.start(ns, 17, original, destination(), 1L, "operator");
        assertThat(cold().resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(preparing);
        directory.update("DELETE FROM virtual_shard_placement WHERE placement_id=?", ns + ":17");
        assertUnavailable(ns);
        assertThatThrownBy(() -> service.start(ns, 17, original, destination(), 1L, "operator"))
                .isInstanceOf(BusinessException.class);
        assertThat(cold().resolve(ns, 18, ShardAccessMode.WRITE).mappingVersion()).isOne();
        assertThatThrownBy(() -> service.repairFromWitness(ns, 17, preparing.mappingVersion() + 1, "ops", "INC-1"))
                .isInstanceOf(BusinessException.class);
        assertThat(service.repairFromWitness(ns, 17, preparing.mappingVersion(), "ops", "INC-1")).isEqualTo(preparing);
        assertThat(service.repairFromWitness(ns, 17, preparing.mappingVersion(), "ops", "INC-1")).isEqualTo(preparing);
        assertThat(cold().resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(preparing);
        assertThat(directory.queryForObject("SELECT COUNT(*) FROM virtual_shard_migration_audit WHERE placement_id=?"
                + " AND operator_name='ops' AND snapshot_json LIKE '%INC-1%'", Long.class, ns + ":17")).isOne();
    }

    @Test
    void independentWitnessSurvivesLocalTransactionRollbackAndRefusesOlderPositiveResponse() {
        String ns = "rewound";
        var original = cold().resolve(ns, 17, ShardAccessMode.WRITE).primary();
        var preparing = service.start(ns, 17, original, destination(), 1L, "operator");
        assertThatThrownBy(() -> new TransactionTemplate(transactions).executeWithoutResult(tx -> service.advance(ns,
                17, preparing.mappingVersion(), ShardMigrationState.COPYING, null, "operator")))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("directory transaction");
        assertThat(cold().resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(preparing);
        directory.execute("ALTER TABLE virtual_shard_migration_audit ADD CONSTRAINT ck_simulate_audit_failure"
                + " CHECK (operator_name <> 'fault-injection')");
        assertThatThrownBy(() -> service.advance(ns, 17, preparing.mappingVersion(), ShardMigrationState.COPYING, null,
                "fault-injection")).isInstanceOf(org.springframework.dao.DataAccessException.class);
        assertThat(directory.queryForObject("SELECT mapping_version FROM virtual_shard_placement WHERE placement_id=?",
                Long.class, ns + ":17")).isEqualTo(preparing.mappingVersion());
        assertUnavailable(ns);
        var repaired = service.repairFromWitness(ns, 17, preparing.mappingVersion() + 1, "ops", "INC-2");
        assertThat(repaired.state()).isEqualTo(ShardMigrationState.COPYING);
        assertThat(cold().resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(repaired);
    }

    @Test
    void unregisteredNamespaceCannotBeMistakenForAnEmptyDirectory() {
        assertUnavailable("unregistered");
    }

    @Test
    void concurrentTransitionsCannotCertifyTwoStatesAtTheSameRevision() throws Exception {
        String ns = "race";
        var original = cold().resolve(ns, 17, ShardAccessMode.WRITE).primary();
        var preparing = service.start(ns, 17, original, destination(), 1L, "operator");
        var gate = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var calls = java.util.stream.IntStream.range(0, 2).mapToObj(i -> pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                try {
                    return i == 0
                            ? service.advance(ns, 17, preparing.mappingVersion(), ShardMigrationState.COPYING, null,
                                    "copy")
                            : service.fail(ns, 17, preparing.mappingVersion(), "stop", "stop");
                } catch (BusinessException expectedLoser) {
                    return null;
                }
            })).toList();
            var winners = new java.util.ArrayList<com.emall.common.sharding.VirtualShardPlacement>();
            for (var call : calls) {
                var result = call.get(15, java.util.concurrent.TimeUnit.SECONDS);
                if (result != null) {
                    winners.add(result);
                }
            }
            assertThat(winners).hasSize(1);
            assertThat(cold().resolve(ns, 17, ShardAccessMode.READ)).isEqualTo(winners.get(0));
            assertThat(winners.get(0).mappingVersion()).isEqualTo(preparing.mappingVersion() + 1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void enrollmentRequiresApprovedInventoryAndCannotResetAWitness(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var file = dir.resolve("inventory.json");
        var bytes = json.writeValueAsBytes(Map.of("namespace", "enrollment", "virtualShardCount", 4096, "baseLayout",
                WitnessFixture.layout(), "placements", java.util.List.of()));
        java.nio.file.Files.write(file, bytes);
        assertThatThrownBy(() -> service.enrollWitness(file, "0".repeat(64))).hasMessageContaining("digest");
        assertUnavailable("enrollment");
        String approved =
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        service.enrollWitness(file, approved);
        var original = cold().resolve("enrollment", 17, ShardAccessMode.WRITE).primary();
        var preparing = service.start("enrollment", 17, original, destination(), 1L, "operator");
        assertThatThrownBy(() -> service.enrollWitness(file, approved))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
        assertThat(cold().resolve("enrollment", 17, ShardAccessMode.WRITE)).isEqualTo(preparing);
    }

    @Test
    void importedStableMigrationNeverRevertsToItsOriginalHashPlacement(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var row = new VirtualShardMigrationEntity();
        String ns = "imported";
        row.setPlacementId(ns + ":17");
        row.setNamespace(ns);
        row.setVirtualShard(17);
        row.setMappingVersion(9L);
        row.setEpoch(2L);
        row.setState("STABLE");
        row.setCutoverCompleted(false);
        row.setPrimaryPlacementJson(json.writeValueAsString(destination()));
        row.setOperatorName("migration-operator");
        row.setCreatedAt(java.time.LocalDateTime.parse("2026-01-01T00:00:00"));
        row.setUpdatedAt(row.getCreatedAt().plusHours(2));
        var bytes = json.writeValueAsBytes(Map.of("namespace", ns, "virtualShardCount", 4096, "baseLayout",
                WitnessFixture.layout(), "placements", java.util.List.of(row)));
        var file = java.nio.file.Files.write(dir.resolve("approved.json"), bytes);
        service.enrollWitness(file,
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)));
        assertUnavailable(ns);
        service.repairFromWitness(ns, 17, 9L, "ops", "INC-3");
        var mapping = cold().resolve(ns, 17, ShardAccessMode.WRITE);
        assertThat(mapping.primary()).isEqualTo(destination());
        assertThat(mapping.epoch()).isEqualTo(2L);
        assertThat(cold().activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE)).contains(destination());
    }

    void assertUnavailable(String ns) {
        assertThatThrownBy(() -> cold().resolve(ns, 17, ShardAccessMode.WRITE)).isInstanceOf(BusinessException.class)
                .hasMessageContaining("unavailable");
        assertThatThrownBy(() -> cold().activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE))
                .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
    }

    @Test
    void approvedDigestAloneDoesNotMakeAnIncompleteOrAmbiguousLayoutValid(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String ns = "invalid-layout";
        String valid = json.writeValueAsString(Map.of("namespace", ns, "virtualShardCount", 4096, "baseLayout",
                WitnessFixture.layout(), "placements", java.util.List.of()));
        for (String input : java.util.List.of(valid.replace("\"baseLayout\"", "\"baseLayouT\""),
                valid.replace("\"databaseShardCount\":1", "\"databaseShardCount\":2,\"databaseShardCount\":1"),
                valid + " {}", "{\"namespace\":\"invalid-layout\",\"virtualShardCount\":4096,\"placements\":[]}")) {
            var file = java.nio.file.Files.writeString(dir.resolve("invalid.json"), input);
            String sha = java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(java.nio.file.Files.readAllBytes(file)));
            assertThatThrownBy(() -> service.enrollWitness(file, sha))
                    .isInstanceOfAny(com.fasterxml.jackson.core.JsonProcessingException.class, BusinessException.class);
            assertUnavailable(ns);
        }
    }

    private HttpVirtualShardPlacementProvider cold() {
        return client(WitnessFixture.properties());
    }

    @Test
    void sameShardCountCannotAuthorizeDifferentPhysicalWritesOrScans(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        String ns = "layout-race";
        register(dir, ns, java.util.List.of(), false);
        var goodProps = WitnessFixture.properties();
        var badProps = WitnessFixture.properties();
        goodProps.setMappingNamespace(ns);
        badProps.setMappingNamespace(ns);
        badProps.setTables(Map.of("orders", new ShardRoutingProperties.TableRule("wrong", 64)));
        var good = new com.emall.common.sharding.DefaultShardRoutingOperations(goodProps, client(goodProps));
        var bad = new com.emall.common.sharding.DefaultShardRoutingOperations(badProps, client(badProps));
        directory.execute("CREATE TABLE test_layout_write (location VARCHAR(80) PRIMARY KEY)");
        var gate = new java.util.concurrent.CyclicBarrier(2);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.function.Supplier<Integer> write =
                    () -> directory.update("INSERT INTO test_layout_write(location) VALUES (?)",
                            com.emall.common.sharding.ShardContext.resolveTableName("orders"));
            var allow = pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return good.execute("orders", 17, write);
            });
            var deny = pool.submit(() -> {
                gate.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return bad.execute("orders", 17, write);
            });
            assertThat(allow.get(10, java.util.concurrent.TimeUnit.SECONDS)).isOne();
            assertThatThrownBy(() -> deny.get(10, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
            assertThat(directory.queryForList("SELECT location FROM test_layout_write", String.class))
                    .containsExactly("orders_17");
            assertThatThrownBy(() -> bad.writablePhysicalKeys("orders")).isInstanceOf(BusinessException.class);
            assertThat(good.writablePhysicalKeys("orders")).isNotEmpty();
            var switched = client(badProps);
            assertThatThrownBy(
                    () -> service.start(ns, 17, destination(), WitnessFixture.layout().placement(17), 1L, "operator"))
                    .hasMessageContaining("approved base placement");
            service.start(ns, 17, WitnessFixture.layout().placement(17), destination(), 1L, "operator");
            assertThatThrownBy(() -> switched.resolve(ns, 17, ShardAccessMode.WRITE))
                    .isInstanceOf(BusinessException.class);
            var legacy = RestClient.create("http://localhost:" + port);
            assertThatThrownBy(() -> legacy.get().uri("/internal/virtual-shards/verified/" + ns + "/17")
                    .header("X-Internal-Token", "route-contract-token").retrieve().toBodilessEntity())
                    .isInstanceOf(org.springframework.web.client.RestClientResponseException.class);
        } finally {
            pool.shutdownNow();
            directory.execute("DROP TABLE test_layout_write");
        }
    }

    @Test
    void attachingToLegacyHeadsCannotDropOrChangeHistory(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        String ns = "legacy-layout";
        var witnessDb = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(witnessUrl,
                witnessUser, witnessPassword));
        register(dir, ns, java.util.List.of(), false);
        var start = service.start(ns, 17, WitnessFixture.layout().placement(17), destination(), 1L, "operator");
        var saved = json.readValue(witnessDb
                .queryForObject("SELECT recovery_json FROM shard_witness_head WHERE namespace=?", String.class, ns),
                VirtualShardMigrationEntity.class);
        witnessDb.update("DELETE FROM shard_witness_layout WHERE namespace=?", ns);
        assertUnavailable(ns);
        assertThatThrownBy(() -> register(dir, ns, java.util.List.of(), true)).isInstanceOf(BusinessException.class);
        saved.setOperatorName("changed");
        assertThatThrownBy(() -> register(dir, ns, java.util.List.of(saved), true))
                .isInstanceOf(BusinessException.class);
        assertUnavailable(ns);
        saved.setOperatorName("operator");
        register(dir, ns, java.util.List.of(saved), true);
        assertThat(cold().resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(start);
        assertThatThrownBy(() -> register(dir, ns, java.util.List.of(saved), true))
                .isInstanceOf(org.springframework.dao.DuplicateKeyException.class);
    }

    private void register(java.nio.file.Path dir, String ns, java.util.List<VirtualShardMigrationEntity> rows,
            boolean attach) throws Exception {
        byte[] bytes = json.writeValueAsBytes(Map.of("namespace", ns, "virtualShardCount", 4096, "baseLayout",
                WitnessFixture.layout(), "placements", rows));
        var path = java.nio.file.Files.write(dir.resolve("layout-inventory.json"), bytes);
        service.enrollWitness(path,
                java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes)),
                attach);
    }

    private HttpVirtualShardPlacementProvider client(ShardRoutingProperties props) {
        return client(props, Duration.ofSeconds(30));
    }

    HttpVirtualShardPlacementProvider client(ShardRoutingProperties props, Duration ttl) {
        return new HttpVirtualShardPlacementProvider(RestClient.builder(), "http://localhost:" + port,
                "route-contract-token", new StaticVirtualShardPlacementProvider(props), ttl, Duration.ofMinutes(1));
    }

    private PhysicalShardPlacement destination() {
        return new PhysicalShardPlacement("emall_order_08", 8, "remote", "cell-b", Map.of("orders", "orders_00"));
    }
}
