package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardWriteFencedException;
import com.emall.common.sharding.VirtualShardPlacement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:h2:mem:virtual-shard;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
        "spring.datasource.username=sa", "spring.datasource.password=",
        "spring.datasource.driver-class-name=org.h2.Driver", "spring.flyway.enabled=true",
        "emall.routing.witness.url=jdbc:h2:mem:migration_witness;MODE=MySQL;DB_CLOSE_DELAY=-1",
        "emall.routing.witness.username=sa", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
        "emall.routing.virtual-shard-migration.mapping-cache-ttl=1ms",
        "emall.routing.virtual-shard-migration.minimum-cutover-delay=2ms",
        "emall.routing.virtual-shard-migration.observation-period=1ms"})
class VirtualShardMigrationPersistenceTest {
    @org.junit.jupiter.api.BeforeAll
    static void initializeWitness() {
        WitnessFixture.initialize("jdbc:h2:mem:migration_witness;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", "order",
                "rollback", "payment");
    }
    @Autowired
    private VirtualShardMigrationService service;
    @Autowired
    private VirtualShardMigrationAuditMapper auditMapper;
    @org.springframework.boot.test.mock.mockito.MockBean
    private MySqlShardSwitchVerifier verifier;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void enforcesEvidenceGatesAndCompletesVersionedCutover(boolean rollback) throws Exception {
        String ns = rollback ? "rollback" : "order";
        JdbcTemplate oldDb = dataShard();
        JdbcTemplate newDb = dataShard();
        PhysicalShardPlacement source = WitnessFixture.layout().placement(42);
        PhysicalShardPlacement target = placement("emall_order_08", 8, "cell-b", "orders_00");

        var preparing = service.start(ns, 42, source, target, 1L, "capacity-controller");
        var copying = service.advance(ns, 42, preparing.mappingVersion(), ShardMigrationState.COPYING, null,
                "capacity-controller");
        var catchingUp = service.advance(ns, 42, copying.mappingVersion(), ShardMigrationState.CATCHING_UP,
                evidence("cursor-100", 100L, 95L, null, null, 5L), "capacity-controller");
        var verifying = service.advance(ns, 42, catchingUp.mappingVersion(), ShardMigrationState.VERIFYING,
                evidence(null, null, 100L, null, null, 0L), "capacity-controller");

        assertThatThrownBy(
                () -> service.advance(ns, 42, verifying.mappingVersion(), ShardMigrationState.CUTOVER_PENDING,
                        evidence(null, null, null, "source", "target", 0L), "capacity-controller"))
                .isInstanceOf(BusinessException.class).hasMessageContaining("checksums");

        var fenced = service.advance(ns, 42, verifying.mappingVersion(), ShardMigrationState.CUTOVER_PENDING,
                evidence(null, null, null, "same", "same", 0L), "capacity-controller");
        assertThatThrownBy(fenced::requireWriteAllowed).isInstanceOf(ShardWriteFencedException.class);

        Thread.sleep(Duration.ofMillis(10).toMillis());
        assertThatThrownBy(() -> service.advance(ns, 42, fenced.mappingVersion(), ShardMigrationState.OBSERVING, null,
                "capacity-controller")).hasMessageContaining("post-fence evidence");
        var proof = compare(fenced, oldDb, newDb);
        org.mockito.Mockito.when(verifier.collect(org.mockito.ArgumentMatchers.eq(fenced),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList()))
                .thenAnswer(call -> compare(fenced, oldDb, newDb));
        var wrong = new VirtualShardMigrationEvidence("other-cursor", 1L, 1L, "other", "other", 0L, proof.fence());
        assertThatThrownBy(
                () -> service.advance(ns, 42, fenced.mappingVersion(), ShardMigrationState.OBSERVING, wrong, "ops"))
                .hasMessageContaining("current database snapshot");
        var id = fenced.migrationId();
        assertThat(id).isNotBlank();
        for (var invalid : java.util.List.of(
                new VirtualShardMigrationEvidence.Fence(id, fenced.mappingVersion(),
                        fenced.cutoverNotBefore().minusSeconds(1), true),
                new VirtualShardMigrationEvidence.Fence(id, fenced.mappingVersion(), Instant.now().plusSeconds(60),
                        true),
                new VirtualShardMigrationEvidence.Fence(id, fenced.mappingVersion(), Instant.now(), false))) {
            var invalidProof = new VirtualShardMigrationEvidence(proof.copyCursor(), proof.sourceRowCount(),
                    proof.targetRowCount(), proof.sourceChecksum(), proof.targetChecksum(), proof.cdcLag(), invalid);
            assertThatThrownBy(() -> service.advance(ns, 42, fenced.mappingVersion(), ShardMigrationState.OBSERVING,
                    invalidProof, "ops")).hasMessageContaining("post-fence evidence");
        }
        var observing = service.advance(ns, 42, fenced.mappingVersion(), ShardMigrationState.OBSERVING, proof,
                "capacity-controller");
        assertThat(observing.primary()).isEqualTo(target);
        assertThat(observing.migrationTarget()).isEqualTo(source);
        assertThat(observing.epoch()).isEqualTo(2L);

        if (rollback) {
            newDb.update("INSERT INTO orders VALUES (101)");
            var freeze = service.rollback(ns, 42, observing.mappingVersion(), null, "ops");
            org.mockito.Mockito.when(verifier.collect(org.mockito.ArgumentMatchers.eq(freeze),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyList()))
                    .thenAnswer(call -> compare(freeze, newDb, oldDb));
            assertThatThrownBy(freeze::requireWriteAllowed).isInstanceOf(ShardWriteFencedException.class);
            Thread.sleep(10);
            assertThatThrownBy(() -> service.rollback(ns, 42, freeze.mappingVersion(), proof, "ops"))
                    .hasMessageContaining("post-fence evidence");
            assertThatThrownBy(
                    () -> service.rollback(ns, 42, freeze.mappingVersion(), compare(freeze, newDb, oldDb), "ops"))
                    .hasMessageContaining("counts and checksums");
            assertThat(service.resolve(ns, 42)).contains(freeze);
            oldDb.update("INSERT INTO orders VALUES (999)");
            assertThatThrownBy(
                    () -> service.rollback(ns, 42, freeze.mappingVersion(), compare(freeze, newDb, oldDb), "ops"))
                    .hasMessageContaining("counts and checksums");
            oldDb.update("UPDATE orders SET id = 101 WHERE id = 999");
            var restored = service.rollback(ns, 42, freeze.mappingVersion(), compare(freeze, newDb, oldDb), "ops");
            assertThat(restored.primary()).isEqualTo(source);
            assertThat(restored.epoch()).isEqualTo(3L);
            var row = auditMapper.selectOne(new QueryWrapper<VirtualShardMigrationAuditEntity>()
                    .eq("placement_id", ns + ":42").eq("new_version", restored.mappingVersion()));
            assertThat(row.getSnapshotJson()).contains("switchEvidence", "writesDrained", "reverse-or-forward-cursor");
            return;
        }

        Thread.sleep(Duration.ofMillis(10).toMillis());
        var cleanup = service.advance(ns, 42, observing.mappingVersion(), ShardMigrationState.CLEANUP, null,
                "capacity-controller");
        var stable = service.advance(ns, 42, cleanup.mappingVersion(), ShardMigrationState.STABLE, null,
                "capacity-controller");

        assertThat(stable.state()).isEqualTo(ShardMigrationState.STABLE);
        assertThat(stable.primary()).isEqualTo(target);
        assertThat(stable.migrationTarget()).isNull();
        assertThat(service.resolve(ns, 42)).contains(stable);
        assertThat(auditMapper
                .selectCount(new QueryWrapper<VirtualShardMigrationAuditEntity>().eq("placement_id", ns + ":42")))
                .isEqualTo(8L);
    }

    private JdbcTemplate dataShard() {
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", ""));
        jdbc.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY)");
        jdbc.update("INSERT INTO orders VALUES (1)");
        return jdbc;
    }

    private VirtualShardMigrationEvidence compare(VirtualShardPlacement frozen, JdbcTemplate source,
            JdbcTemplate target) {
        var sourceRows = source.queryForList("SELECT id FROM orders ORDER BY id", Long.class);
        var targetRows = target.queryForList("SELECT id FROM orders ORDER BY id", Long.class);
        return new VirtualShardMigrationEvidence("reverse-or-forward-cursor", (long) sourceRows.size(),
                (long) targetRows.size(), sourceRows.toString(), targetRows.toString(), 0L,
                new VirtualShardMigrationEvidence.Fence(frozen.migrationId(), frozen.mappingVersion(), Instant.now(),
                        true));
    }

    @Test
    void matchingOperatorClaimsCannotReplaceAnIndependentDatabaseCheck() throws Exception {
        var source = WitnessFixture.layout().placement(13);
        var target = placement("emall_order_09", 9, "cell-b", "orders_13");
        var preparing = service.start("order", 13, source, target, 1L, "operator");
        var copying =
                service.advance("order", 13, preparing.mappingVersion(), ShardMigrationState.COPYING, null, "operator");
        var catching = service.advance("order", 13, copying.mappingVersion(), ShardMigrationState.CATCHING_UP,
                evidence("claimed", 1L, 1L, "same", "same", 0L), "operator");
        var verified = service.advance("order", 13, catching.mappingVersion(), ShardMigrationState.VERIFYING, null,
                "operator");
        var prefix = "a".repeat(128);
        assertThatThrownBy(
                () -> service.advance("order", 13, verified.mappingVersion(), ShardMigrationState.CUTOVER_PENDING,
                        evidence(null, null, null, prefix + "1", prefix + "2", 0L), "operator"))
                .hasMessageContaining("storage limit");
        var frozen = service.advance("order", 13, verified.mappingVersion(), ShardMigrationState.CUTOVER_PENDING, null,
                "operator");
        Thread.sleep(10);
        var claims = compare(frozen, dataShard(), dataShard());
        assertThatThrownBy(() -> service.advance("order", 13, frozen.mappingVersion(), ShardMigrationState.OBSERVING,
                claims, "operator")).isInstanceOf(BusinessException.class);
        assertThat(service.resolve("order", 13)).contains(frozen);
    }

    @Test
    void rollsBackBeforeCutoverWithoutChangingEpoch() {
        PhysicalShardPlacement source = WitnessFixture.layout().placement(7);
        PhysicalShardPlacement target = placement("emall_payment_08", 8, "cell-b", "payments_00");

        var preparing = service.start("payment", 7, source, target, 1L, "capacity-controller");
        var rolledBack = service.rollback("payment", 7, preparing.mappingVersion(), null, "capacity-controller");

        assertThat(rolledBack.state()).isEqualTo(ShardMigrationState.ROLLED_BACK);
        assertThat(rolledBack.primary()).isEqualTo(source);
        assertThat(rolledBack.migrationTarget()).isNull();
        assertThat(rolledBack.epoch()).isEqualTo(1L);
    }

    private VirtualShardMigrationEvidence evidence(String cursor, Long sourceRows, Long targetRows,
            String sourceChecksum, String targetChecksum, Long cdcLag) {
        return new VirtualShardMigrationEvidence(cursor, sourceRows, targetRows, sourceChecksum, targetChecksum, cdcLag,
                null);
    }

    private PhysicalShardPlacement placement(String database, int databaseIndex, String cell, String table) {
        return new PhysicalShardPlacement(database, databaseIndex, "cn-east-1", cell, Map.of("orders", table));
    }
}
