package com.emall.routing;

import static com.emall.common.sharding.ShardMigrationState.CATCHING_UP;
import static com.emall.common.sharding.ShardMigrationState.COPYING;
import static com.emall.common.sharding.ShardMigrationState.CUTOVER_PENDING;
import static com.emall.common.sharding.ShardMigrationState.OBSERVING;
import static com.emall.common.sharding.ShardMigrationState.VERIFYING;
import static com.emall.routing.SharedShardHandoff.Action.ACTIVATE;
import static com.emall.routing.SharedShardHandoff.Action.FREEZE;
import static com.emall.routing.SharedShardHandoff.Action.REPLAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardRoutingProperties.KeyHash;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {"spring.datasource.url=jdbc:h2:mem:handoff;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "spring.datasource.username=sa", "spring.datasource.password=", "spring.flyway.enabled=true",
                "spring.datasource.driver-class-name=org.h2.Driver", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
                "emall.routing.witness.url=jdbc:h2:mem:handoff_heads;MODE=MySQL;DB_CLOSE_DELAY=-1",
                "emall.routing.witness.username=sa", "emall.routing.virtual-shard-migration.virtual-shard-count=4",
                "emall.routing.virtual-shard-migration.minimum-cutover-delay=100ms",
                "emall.routing.virtual-shard-migration.observation-period=100ms",
                "emall.routing.virtual-shard-migration.mapping-cache-ttl=50ms"})
class SharedShardHandoffMySqlIT {
    private static final ShardBaseLayout LAYOUT =
            new ShardBaseLayout(4, KeyHash.MODULO_V1, "source", 1, "region", "cell", Map.of(), Map.of("product",
                    new ShardBaseLayout.Table("items", 1), "outbox_event", new ShardBaseLayout.Table("events", 1)));
    private static final PhysicalShardPlacement TARGET = new PhysicalShardPlacement("dest", 1, "region", "cell",
            Map.of("product", "goods", "outbox_event", "changes"));

    @TempDir
    static Path sourceWork;
    @TempDir
    static Path targetWork;
    @RegisterExtension
    static final MySqlContractDatabase SOURCE = new MySqlContractDatabase(() -> sourceWork, false);
    @RegisterExtension
    static final MySqlContractDatabase DEST = new MySqlContractDatabase(() -> targetWork, false);

    @Autowired
    private ApplicationContext context;

    @BeforeAll
    static void init() {
        WitnessFixture.initialize("jdbc:h2:mem:handoff_heads;MODE=MySQL;DB_CLOSE_DELAY=-1", "sa", "", LAYOUT,
                "product");
    }

    private ShardSwitchCheckProperties.Endpoint endpoint(MySqlContractDatabase database,
            PhysicalShardPlacement placement) {
        return endpoint(database, placement, 1);
    }

    private ShardSwitchCheckProperties.Endpoint endpoint(MySqlContractDatabase database,
            PhysicalShardPlacement placement, int shard) {
        var data = database.dataSource();
        var jdbc = new JdbcTemplate(data);
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + placement.resolveTableName("product")
                + "(sku_id BIGINT PRIMARY KEY,qty INT)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS " + placement.resolveTableName("outbox_event")
                + "(id BIGINT PRIMARY KEY,aggregate_type VARCHAR(32),aggregate_id VARCHAR(32),"
                + "status VARCHAR(32) DEFAULT 'NEW',claimed_until TIMESTAMP(6) NULL)");
        jdbc.execute("CREATE TABLE IF NOT EXISTS outbox_aggregate_sequence("
                + "aggregate_key VARCHAR(256) PRIMARY KEY,revision BIGINT)");
        var uuid = UUID.fromString(jdbc.queryForObject("SELECT @@GLOBAL.server_uuid", String.class));
        return new ShardSwitchCheckProperties.Endpoint("product", shard, placement, uuid, "127.0.0.1",
                URI.create(data.getUrl().substring(5)).getPort(), "emall_contract", "root", data.getPassword());
    }

    private VirtualShardMigrationService operator(MySqlShardSwitchVerifier verifier) {
        return new VirtualShardMigrationService(context.getBean(VirtualShardMigrationMapper.class),
                context.getBean(VirtualShardMigrationAuditMapper.class),
                context.getBean(VirtualShardMigrationProperties.class), context.getBean(ObjectMapper.class),
                context.getBean(VirtualShardVersionWitness.class), context.getBean(PlatformTransactionManager.class),
                verifier);
    }

    @Test
    void switchesAndReversesOnlyTheFrozenSliceThroughTheWitnessedDirectory() throws Exception {
        var properties = new ShardSwitchCheckProperties();
        var left = LAYOUT.placement(1);
        properties.setEndpoints(List.of(endpoint(SOURCE, left), endpoint(DEST, TARGET)));
        var old = new JdbcTemplate(SOURCE.dataSource());
        var next = new JdbcTemplate(DEST.dataSource());
        old.update("INSERT INTO items VALUES(5,30),(6,20),(9,40)");
        next.update("INSERT INTO goods VALUES(6,100)");
        var unapproved = operator(new MySqlShardSwitchVerifier(properties));
        var planned = unapproved.start("product", 1, left, TARGET, 1L, "ops");
        String id = planned.migrationId();
        properties.setSharedMigrationId(UUID.fromString(id));
        var verifier = new MySqlShardSwitchVerifier(properties);
        var service = operator(verifier);
        service.sourceFence(SharedShardFence.Action.INSTALL, "product", 1, planned.mappingVersion(), id);
        service.copyShard(SharedShardCopy.Action.PREPARE, "product", 1, planned.mappingVersion(), id);
        var copying = service.advance("product", 1, planned.mappingVersion(), COPYING, null, "ops");
        assertThat(
                service.copyShard(SharedShardCopy.Action.BASELINE, "product", 1, copying.mappingVersion(), id).rows())
                .isEqualTo(2);
        var claim = new VirtualShardMigrationEvidence("baseline", 2L, 2L, "same", "same", 0L, null);
        long version = copying.mappingVersion();
        for (var phase : List.of(CATCHING_UP, VERIFYING, CUTOVER_PENDING)) {
            version = service.advance("product", 1, version, phase, claim, "ops").mappingVersion();
        }
        long forward = version;
        old.update("UPDATE items SET qty=31 WHERE sku_id=5");
        var freezeAt = service.resolve("product", 1).orElseThrow().cutoverNotBefore();
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(freezeAt));
        assertThatThrownBy(() -> service.collect("product", 1, forward)).hasMessageContaining("frozen");
        service.sourceFence(SharedShardFence.Action.FREEZE, "product", 1, forward, id);
        assertThatThrownBy(() -> service.collect("product", 1, forward)).hasMessageContaining("unacknowledged");
        service.copyShard(SharedShardCopy.Action.REPLAY, "product", 1, forward, id);
        var checked = service.collect("product", 1, forward);
        assertThat(checked.sourceRowCount()).isEqualTo(2);
        assertThat(checked.copyCursor()).startsWith("shared:" + id);
        var observing = service.advance("product", 1, forward, OBSERVING, checked, "ops");
        long current = observing.mappingVersion();
        assertThat(service.resolve("product", 1).orElseThrow().primary()).isEqualTo(TARGET);
        assertThatThrownBy(() -> old.update("DELETE FROM items WHERE sku_id=5")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> next.update("DELETE FROM goods WHERE sku_id=5")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> unapproved.handoff(ACTIVATE, "product", 1, current, id))
                .hasMessageContaining("approval");
        assertThatThrownBy(() -> service.handoff(ACTIVATE, "product", 1, forward, id)).hasMessageContaining("version");
        assertThatThrownBy(() -> verifier.handoff(observing, LAYOUT).run(ACTIVATE, failAt(2)))
                .hasMessageContaining("interrupted");
        assertThatThrownBy(() -> next.update("DELETE FROM goods WHERE sku_id=5")).hasMessageContaining("fenced");
        service.handoff(ACTIVATE, "product", 1, current, id);
        next.update("UPDATE goods SET qty=32 WHERE sku_id=5");
        next.update("DELETE FROM goods WHERE sku_id=9");
        next.update("INSERT INTO goods VALUES(13,77)");
        next.update("INSERT INTO changes(id,aggregate_type,aggregate_id) VALUES(71,'Product','13')");
        service.handoff(ACTIVATE, "product", 1, current, id);
        assertThat(old.update("UPDATE items SET qty=21 WHERE sku_id=6")).isOne();
        assertThatThrownBy(() -> verifier.handoff(observing, LAYOUT).run(REPLAY, failAt(3)))
                .hasMessageContaining("interrupted");
        assertThat(old.queryForObject("SELECT qty FROM items WHERE sku_id=5", Integer.class)).isEqualTo(32);
        assertThat(service.handoff(REPLAY, "product", 1, current, id).owners()).isEqualTo(3);
        assertThat(service.auditSlice("product", 1, current).isSameRoutedData()).isTrue();

        next.update("UPDATE goods SET qty=33 WHERE sku_id=5");
        var pending = service.rollback("product", 1, current, null, "ops");
        long reverse = pending.mappingVersion();
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(pending.cutoverNotBefore()));
        assertThatThrownBy(() -> service.collect("product", 1, reverse)).hasMessageContaining("frozen");
        next.update("UPDATE changes SET status='PROCESSING',claimed_until=CURRENT_TIMESTAMP(6)+INTERVAL 5 MINUTE");
        assertThatThrownBy(() -> service.handoff(FREEZE, "product", 1, reverse, id)).hasMessageContaining("outbox");
        assertThat(next.update("UPDATE changes SET status='PUBLISHED',claimed_until=NULL WHERE id=71")).isOne();
        service.handoff(FREEZE, "product", 1, reverse, id);
        assertThatThrownBy(() -> service.handoff(ACTIVATE, "product", 1, reverse, id)).hasMessageContaining("phase");
        assertThatThrownBy(() -> service.collect("product", 1, reverse)).hasMessageContaining("unacknowledged");
        assertThat(service.handoff(REPLAY, "product", 1, reverse, id).owners()).isEqualTo(2);
        var reversed = service.collect("product", 1, reverse);
        assertThat(reversed.copyCursor()).isNotEqualTo(checked.copyCursor());
        assertThatThrownBy(() -> service.rollback("product", 1, reverse, checked, "ops"))
                .hasMessageContaining("evidence");
        var restored = service.rollback("product", 1, reverse, reversed, "ops");
        assertThat(restored.primary()).isEqualTo(left);
        assertThat(restored.epoch()).isEqualTo(planned.epoch() + 2);
        assertThatThrownBy(() -> old.update("DELETE FROM items WHERE sku_id=5")).hasMessageContaining("fenced");
        service.handoff(ACTIVATE, "product", 1, restored.mappingVersion(), id);
        assertThat(old.queryForList("SELECT qty FROM items WHERE sku_id IN (5,6,9,13) ORDER BY sku_id", Integer.class))
                .containsExactly(33, 21, 77);
        assertThat(old.queryForList("SELECT id FROM events", Integer.class)).containsExactly(71);
        assertThat(old.queryForObject("SELECT status FROM events WHERE id=71", String.class)).isEqualTo("PUBLISHED");
        assertThat(old.update("UPDATE items SET qty=34 WHERE sku_id=5")).isOne();
        assertThatThrownBy(() -> next.update("DELETE FROM goods WHERE sku_id=5")).hasMessageContaining("fenced");
        assertThat(next.update("UPDATE goods SET qty=101 WHERE sku_id=6")).isOne();
        assertThatThrownBy(() -> service.start("product", 1, left, TARGET, restored.mappingVersion(), "ops"))
                .hasMessageContaining("retire");
        service.handoff(SharedShardHandoff.Action.RETIRE, "product", 1, restored.mappingVersion(), id);
        assertThat(old.update("UPDATE items SET qty=35 WHERE sku_id=5")).isOne();
        assertThatThrownBy(() -> next.update("DELETE FROM goods WHERE sku_id=5")).hasMessageContaining("fenced");
    }

    @Test
    void preservesEveryAcceptedIncrementThroughLiveCutoverAndRollback() throws Exception {
        var properties = new ShardSwitchCheckProperties();
        var left = LAYOUT.placement(0);
        properties.setEndpoints(List.of(endpoint(SOURCE, left, 0), endpoint(DEST, TARGET, 0)));
        var old = new JdbcTemplate(SOURCE.dataSource());
        var next = new JdbcTemplate(DEST.dataSource());
        old.update("INSERT INTO items VALUES(8,0)");
        var plan = operator(new MySqlShardSwitchVerifier(properties)).start("product", 0, left, TARGET, 1L, "ops");
        String id = plan.migrationId();
        properties.setSharedMigrationId(UUID.fromString(id));
        var service = operator(new MySqlShardSwitchVerifier(properties));
        service.sourceFence(SharedShardFence.Action.INSTALL, "product", 0, plan.mappingVersion(), id);
        service.copyShard(SharedShardCopy.Action.PREPARE, "product", 0, plan.mappingVersion(), id);
        var copying = service.advance("product", 0, plan.mappingVersion(), COPYING, null, "ops");
        service.copyShard(SharedShardCopy.Action.BASELINE, "product", 0, copying.mappingVersion(), id);
        var traffic = new SharedShardTraffic(old.getDataSource(), next.getDataSource(),
                () -> service.resolve("product", 0).orElseThrow().primary().equals(TARGET));
        try (traffic) {
            traffic.awaitActivity(true, false);
            var claim = new VirtualShardMigrationEvidence("baseline", 1L, 1L, "same", "same", 0L, null);
            var phase = copying;
            for (var state : List.of(CATCHING_UP, VERIFYING, CUTOVER_PENDING)) {
                phase = service.advance("product", 0, phase.mappingVersion(), state, claim, "ops");
            }
            var forward = phase.mappingVersion();
            var deadline = phase.cutoverNotBefore();
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(deadline));
            service.sourceFence(SharedShardFence.Action.FREEZE, "product", 0, forward, id);
            traffic.awaitActivity(false, false);
            service.copyShard(SharedShardCopy.Action.REPLAY, "product", 0, forward, id);
            var checked = service.collect("product", 0, forward);
            var observing = service.advance("product", 0, forward, OBSERVING, checked, "ops");
            traffic.awaitActivity(false, false);
            assertThat(next.queryForObject("SELECT qty FROM goods WHERE sku_id=8", Integer.class))
                    .isEqualTo(traffic.totalWrites());
            service.handoff(ACTIVATE, "product", 0, observing.mappingVersion(), id);
            traffic.awaitActivity(false, true);
            var pending = service.rollback("product", 0, observing.mappingVersion(), null, "ops");
            var reverse = pending.mappingVersion();
            Awaitility.await().atMost(Duration.ofSeconds(5))
                    .until(() -> Instant.now().isAfter(pending.cutoverNotBefore()));
            service.handoff(FREEZE, "product", 0, reverse, id);
            traffic.awaitActivity(false, false);
            service.handoff(REPLAY, "product", 0, reverse, id);
            var reversed = service.collect("product", 0, reverse);
            var restored = service.rollback("product", 0, reverse, reversed, "ops");
            traffic.awaitActivity(false, false);
            assertThat(old.queryForObject("SELECT qty FROM items WHERE sku_id=8", Integer.class))
                    .isEqualTo(traffic.totalWrites());
            service.handoff(ACTIVATE, "product", 0, restored.mappingVersion(), id);
            traffic.awaitActivity(true, false);
        }
        assertThat(old.queryForObject("SELECT qty FROM items WHERE sku_id=8", Integer.class))
                .isEqualTo(traffic.totalWrites());
    }

    @Test
    void requiresActivationBeforeCleanupAndKeepsTheOldPrimaryFencedAfterRetirement() throws Exception {
        var properties = new ShardSwitchCheckProperties();
        var left = LAYOUT.placement(3);
        properties.setEndpoints(List.of(endpoint(SOURCE, left, 3), endpoint(DEST, TARGET, 3)));
        var old = new JdbcTemplate(SOURCE.dataSource());
        var next = new JdbcTemplate(DEST.dataSource());
        old.update("INSERT INTO items VALUES(7,17)");
        var plan = operator(new MySqlShardSwitchVerifier(properties)).start("product", 3, left, TARGET, 1L, "ops");
        String id = plan.migrationId();
        properties.setSharedMigrationId(UUID.fromString(id));
        var verifier = new MySqlShardSwitchVerifier(properties);
        var service = operator(verifier);
        service.sourceFence(SharedShardFence.Action.INSTALL, "product", 3, plan.mappingVersion(), id);
        service.copyShard(SharedShardCopy.Action.PREPARE, "product", 3, plan.mappingVersion(), id);
        var copying = service.advance("product", 3, plan.mappingVersion(), COPYING, null, "ops");
        service.copyShard(SharedShardCopy.Action.BASELINE, "product", 3, copying.mappingVersion(), id);
        var claim = new VirtualShardMigrationEvidence("baseline", 1L, 1L, "same", "same", 0L, null);
        var pending = copying;
        for (var phase : List.of(CATCHING_UP, VERIFYING, CUTOVER_PENDING)) {
            pending = service.advance("product", 3, pending.mappingVersion(), phase, claim, "ops");
        }
        var deadline = pending.cutoverNotBefore();
        Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> Instant.now().isAfter(deadline));
        long version = pending.mappingVersion();
        service.sourceFence(SharedShardFence.Action.FREEZE, "product", 3, version, id);
        var checked = service.collect("product", 3, version);
        var observing = service.advance("product", 3, version, OBSERVING, checked, "ops");
        var cleanup = com.emall.common.sharding.ShardMigrationState.CLEANUP;
        assertThatThrownBy(() -> service.advance("product", 3, observing.mappingVersion(), cleanup, claim, "ops"))
                .hasMessageContaining("activated");
        service.handoff(ACTIVATE, "product", 3, observing.mappingVersion(), id);
        var cleaning = service.advance("product", 3, observing.mappingVersion(), cleanup, claim, "ops");
        var committed = service.advance("product", 3, cleaning.mappingVersion(),
                com.emall.common.sharding.ShardMigrationState.STABLE, null, "ops");
        assertThat(committed.migrationId()).isEqualTo(id);
        assertThatThrownBy(() -> verifier.handoff(committed, LAYOUT).run(SharedShardHandoff.Action.RETIRE, failAt(2)))
                .hasMessageContaining("interrupted");
        service.handoff(SharedShardHandoff.Action.RETIRE, "product", 3, committed.mappingVersion(), id);
        var stable = service.resolve("product", 3).orElseThrow();
        assertThat(stable.migrationId()).isNull();
        assertThat(stable.primary()).isEqualTo(TARGET);
        assertThat(next.update("UPDATE goods SET qty=18 WHERE sku_id=7")).isOne();
        assertThatThrownBy(() -> old.update("DELETE FROM items WHERE sku_id=7")).hasMessageContaining("fenced");
        assertThat(
                next.queryForObject("SELECT COUNT(*) FROM emall_shard_fence WHERE migration_id=?", Integer.class, id))
                .isZero();
    }

    private static Runnable failAt(int boundary) {
        var calls = new AtomicInteger();
        return () -> {
            if (calls.incrementAndGet() == boundary) {
                throw new IllegalStateException("interrupted");
            }
        };
    }
}
