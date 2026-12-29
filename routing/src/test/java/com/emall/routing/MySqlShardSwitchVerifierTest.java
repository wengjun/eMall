package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

class MySqlShardSwitchVerifierTest {
    private final ShardBaseLayout layout = new ShardBaseLayout(2, ShardRoutingProperties.KeyHash.MODULO_V1, "db", 2,
            "region", "cell", Map.of(), Map.of("orders", new ShardBaseLayout.Table("orders", 1)));
    private final PhysicalShardPlacement target =
            new PhysicalShardPlacement("db_02", 2, "region", "cell", Map.of("orders", "orders"));

    @Test
    void onlyInternalOperationsMayStartAFullTableCheck() {
        var service = mock(VirtualShardMigrationService.class);
        var controller = new VirtualShardMigrationController(service, "approved");
        assertThatThrownBy(() -> controller.collect("order", 0, 6, "other")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> controller.auditSlice("order", 0, 6, "other")).isInstanceOf(BusinessException.class);
        verifyNoInteractions(service);
        controller.collect("order", 0, 6, "approved");
        verify(service).collect("order", 0, 6);
    }

    @Test
    void rejectsMissingOrUnapprovedDestinationsBeforeOpeningConnections() {
        var properties = new ShardSwitchCheckProperties();
        var frozen = frozen(0, target);
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(properties).collect(frozen, layout, List.of(frozen)))
                .hasMessageContaining("no approved database");
        properties.setEndpoints(List.of(endpoint(layout.placement(0), UUID.randomUUID()),
                endpoint(layout.placement(1), UUID.randomUUID())));
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(properties).collect(frozen, layout, List.of(frozen)))
                .hasMessageContaining("no approved database");
    }

    @Test
    void requiresDistinctAuxiliaryTablesWithoutChangingTheApprovedLayout() {
        var original = layout.placement(0);
        var expanded = ShardTransferTables.include("order", original);
        assertThat(original.physicalTables()).containsOnlyKeys("orders");
        assertThat(expanded.physicalTables()).containsOnlyKeys("orders", "order_route_index",
                "outbox_aggregate_sequence", "idempotency_record", "processed_message", "consumed_aggregate_version",
                "order_record_archive", "outbox_event_archive", "idempotency_record_archive");
        assertThat(ShardTransferTables.include("inventory", original).physicalTables())
                .containsKeys("inventory_reservation_archive", "outbox_event_archive", "idempotency_record_archive")
                .doesNotContainKey("archive_checkpoint");
        assertThat(ShardTransferTables.include("payment", original).physicalTables())
                .containsKeys("payment_order_archive", "payment_ledger_entry_archive",
                        "payment_channel_statement_archive", "payment_reconciliation_record_archive",
                        "outbox_event_archive", "idempotency_record_archive")
                .doesNotContainKey("archive_checkpoint");
        var alias =
                new PhysicalShardPlacement("src", 0, "region", "cell", Map.of("product", "OUTBOX_AGGREGATE_SEQUENCE"));
        assertThatThrownBy(() -> ShardTransferTables.include("product", alias)).hasMessageContaining("aliases");
        assertThatThrownBy(() -> ShardTransferTables.include("unknown", original)).hasMessageContaining("namespace");
        assertThat(ShardTransferTables.copyOrder("payment_route_index"))
                .isLessThan(ShardTransferTables.copyOrder("payment_refund_order"));
        assertThat(ShardTransferTables.copyOrder("inventory_stock_ledger"))
                .isLessThan(ShardTransferTables.copyOrder("outbox_aggregate_sequence"));
    }

    @Test
    void bindsSharedApprovalFromTheDocumentedPropertyAndRejectsMalformedValues() {
        String prefix = "emall.routing.switch-check";
        String property = prefix + ".shared-migration-id";
        var id = UUID.randomUUID();
        var approved = new Binder(new MapConfigurationPropertySource(Map.of(property, id.toString())));
        assertThat(approved.bind(prefix, ShardSwitchCheckProperties.class).get().getSharedMigrationId()).isEqualTo(id);
        var invalid = new Binder(new MapConfigurationPropertySource(Map.of(property, "all")));
        assertThatThrownBy(() -> invalid.bind(prefix, ShardSwitchCheckProperties.class))
                .isInstanceOf(BindException.class);
    }

    @Test
    void handoffRequiresExplicitApprovalForTheExactMigration() {
        var properties = new ShardSwitchCheckProperties();
        var frozen = frozen(0, target);
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(properties).handoff(frozen, layout))
                .hasMessageContaining("approval");
        properties.setSharedMigrationId(UUID.randomUUID());
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(properties).collect(frozen, layout, List.of(frozen)))
                .hasMessageContaining("approval");
    }

    @Test
    void permitsOnlyTheHandoffCommandsForEachPhase() {
        for (var phase : ShardMigrationState.values()) {
            var allowed = java.util.Arrays.stream(SharedShardHandoff.Action.values())
                    .filter(action -> action.allowed(phase)).toList();
            switch (phase) {
                case OBSERVING -> assertThat(allowed).containsExactly(SharedShardHandoff.Action.ACTIVATE,
                        SharedShardHandoff.Action.REPLAY);
                case ROLLBACK_PENDING -> assertThat(allowed).containsExactly(SharedShardHandoff.Action.REPLAY,
                        SharedShardHandoff.Action.FREEZE);
                case ROLLED_BACK -> assertThat(allowed).containsExactly(SharedShardHandoff.Action.ACTIVATE,
                        SharedShardHandoff.Action.RETIRE);
                case STABLE -> assertThat(allowed).containsExactly(SharedShardHandoff.Action.RETIRE);
                default -> assertThat(allowed).as(phase.name()).isEmpty();
            }
        }
        assertThatThrownBy(() -> RoutingApplication.main(new String[]{"shard-handoff", "freeze"}))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("migrationId");
    }

    @Test
    void permitsOnlyTheCopyCommandsApprovedForEachMigrationPhase() {
        for (var phase : ShardMigrationState.values()) {
            var allowed = java.util.Arrays.stream(SharedShardCopy.Action.values())
                    .filter(action -> action.allowed(phase)).toList();
            switch (phase) {
                case PREPARING -> assertThat(allowed).containsExactly(SharedShardCopy.Action.PREPARE);
                case COPYING -> assertThat(allowed).containsExactly(SharedShardCopy.Action.BASELINE);
                case CATCHING_UP, VERIFYING, CUTOVER_PENDING ->
                    assertThat(allowed).containsExactly(SharedShardCopy.Action.REPLAY);
                case ROLLED_BACK -> assertThat(allowed).containsExactly(SharedShardCopy.Action.DISCARD);
                default -> assertThat(allowed).as(phase.name()).isEmpty();
            }
        }
    }

    @Test
    void rejectsPartialFenceCoverageAndNoncanonicalMigrationIdsBeforeConnecting() {
        var source = endpoint(layout.placement(0), UUID.randomUUID());
        assertThatThrownBy(() -> new SharedShardFence(source, frozen(0, target), layout))
                .hasMessageContaining("complete approved source");
        var tables = Map.of("order_record", new ShardBaseLayout.Table("orders", 1), "order_create_saga",
                new ShardBaseLayout.Table("saga", 1), "order_payment_confirmation",
                new ShardBaseLayout.Table("payments", 1), "outbox_event", new ShardBaseLayout.Table("events", 1));
        var full = new ShardBaseLayout(4, ShardRoutingProperties.KeyHash.MODULO_V1, "src", 1, "us", "west", Map.of(),
                tables);
        var approved = endpoint(full.placement(0), UUID.randomUUID());
        var invalid = new VirtualShardPlacement("order", 0, 2, 1, ShardMigrationState.PREPARING, full.placement(0),
                target, null, Instant.EPOCH, "unapproved' value");
        assertThatThrownBy(() -> new SharedShardFence(approved, invalid, full)).hasMessageContaining("identity");
        var config = new ShardSwitchCheckProperties();
        config.setEndpoints(List.of(approved));
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(config).sourceFence(invalid, full))
                .hasMessageContaining("no approved database");
        config.setEndpoints(List.of(approved, endpoint(target, UUID.randomUUID())));
        assertThatThrownBy(() -> new MySqlShardSwitchVerifier(config).sourceFence(invalid, full))
                .hasMessageContaining("complete table set");
    }

    @Test
    void rejectsAnAliasedServerInvalidIdentifiersAndUnboundedScans() {
        var properties = new ShardSwitchCheckProperties();
        var uuid = UUID.randomUUID();
        assertThat(endpoint(target, uuid).toString()).doesNotContain("test-secret");
        properties.setEndpoints(List.of(endpoint(layout.placement(0), uuid), endpoint(target, uuid)));
        assertThatThrownBy(properties::approved).hasMessageContaining("distinct databases");
        var unsupported = new PhysicalShardPlacement("db_01", 1, "region", "cell", Map.of("orders", "orders.other"));
        properties.setEndpoints(List.of(endpoint(unsupported, uuid)));
        assertThatThrownBy(properties::approved).hasMessageContaining("invalid dedicated");
        properties.setMaxRows(0);
        assertThatThrownBy(properties::approved).hasMessageContaining("row limit");
        properties.setMaxRows(1_000_001);
        assertThatThrownBy(properties::approved).hasMessageContaining("row limit");
        assertThatThrownBy(() -> MySqlShardSwitchVerifier.requireTime(System.nanoTime() - 1))
                .hasMessageContaining("permitted scan time");
    }

    @Test
    void boundsEachSegmentIndependentlyOfTheTotalRowBudget() {
        var properties = new ShardSwitchCheckProperties();
        assertThat(properties.getSegmentRows()).isEqualTo(2_048);
        properties.setSegmentRows(0);
        assertThatThrownBy(properties::approved).hasMessageContaining("segment size");
        properties.setSegmentRows(8_193);
        assertThatThrownBy(properties::approved).hasMessageContaining("segment size");
        properties.setSegmentRows(8_192);
        properties.setMaxRows(1);
        assertThat(properties.approved()).isEmpty();
    }

    @Test
    void aDedicatedSwitchIncludesUnmappedTablesExactlyOnceAndRejectsMissingMappings() {
        var mapping = Map.of("product", "product_03");
        var physical = Set.of("product_03", "outbox_aggregate_sequence", "product");
        assertThat(MySqlShardDigest.includeUnrouted(mapping, physical))
                .containsExactlyInAnyOrderEntriesOf(Map.of("product", "product_03", "aux:product", "product",
                        "aux:outbox_aggregate_sequence", "outbox_aggregate_sequence"));
        assertThatThrownBy(() -> MySqlShardDigest.includeUnrouted(mapping, Set.of("product")))
                .hasMessageContaining("absent");
        var aliases = Map.of("a", "product_03", "b", "product_03");
        assertThatThrownBy(() -> MySqlShardDigest.includeUnrouted(aliases, physical)).hasMessageContaining("aliased");
    }

    @Test
    void checksUnmigratedShardsAndConcurrentTargetsAgainstTheFrozenPair() {
        var frozen = frozen(0, target);
        var shared = frozen(0, layout.placement(1));
        assertThatThrownBy(() -> MySqlShardSwitchVerifier.requireExclusivePlacement(shared, layout, List.of(shared)))
                .hasMessageContaining("shared");
        assertThatThrownBy(() -> MySqlShardSwitchVerifier.requireExclusivePlacement(frozen, layout,
                List.of(frozen, frozen(1, target)))).hasMessageContaining("shared");
        assertThatThrownBy(() -> MySqlShardSwitchVerifier.requireExclusivePlacement(frozen, layout, List.of(shared)))
                .hasMessageContaining("mapping changed");
        MySqlShardSwitchVerifier.requireExclusivePlacement(frozen, layout, List.of(frozen));
    }

    @Test
    void rowOwnershipUsesTheWritersHashNotThePhysicalTableOrLegacyShardColumn() {
        var properties = new ShardRoutingProperties();
        properties.setVirtualShardCount(4096);
        for (var algorithm : ShardRoutingProperties.KeyHash.values()) {
            properties.setKeyHash(algorithm);
            var verified = ShardBaseLayout.capture(properties);
            for (long key : new long[]{1, 4097, 9007199254740993L, Long.MAX_VALUE}) {
                int shard = properties.virtualShard(key);
                assertThat(ShardSliceAudit.belongs(verified, shard, Long.toString(key))).isTrue();
                assertThat(ShardSliceAudit.belongs(verified, shard ^ 1, Long.toString(key))).isFalse();
            }
        }
        for (String invalid : new String[]{null, "", "0", "-1", "+1", "01", "9223372036854775808"}) {
            assertThatThrownBy(() -> ShardSliceAudit.belongs(layout, 0, invalid))
                    .hasMessageContaining("business owner");
        }
    }

    private VirtualShardPlacement frozen(int shard, PhysicalShardPlacement destination) {
        return new VirtualShardPlacement("order", shard, 6, 1, ShardMigrationState.CUTOVER_PENDING,
                layout.placement(shard), destination, Instant.EPOCH, Instant.EPOCH, "migration");
    }

    private Endpoint endpoint(PhysicalShardPlacement placement, UUID id) {
        return new Endpoint("order", 0, placement, id, "127.0.0.1", 3306, "emall_test", "audit", "test-secret");
    }
}
