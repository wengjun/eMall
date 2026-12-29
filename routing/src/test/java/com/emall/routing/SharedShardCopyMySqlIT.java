package com.emall.routing;

import static com.emall.routing.SharedShardCopy.Action.BASELINE;
import static com.emall.routing.SharedShardCopy.Action.DISCARD;
import static com.emall.routing.SharedShardCopy.Action.PREPARE;
import static com.emall.routing.SharedShardCopy.Action.REPLAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties.KeyHash;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import com.emall.testsupport.MySqlContractDatabase;
import java.net.URI;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;

class SharedShardCopyMySqlIT {
    @TempDir
    static Path sourceWork;
    @TempDir
    static Path targetWork;
    @RegisterExtension
    static final MySqlContractDatabase SOURCE = new MySqlContractDatabase(() -> sourceWork, false);
    @RegisterExtension
    static final MySqlContractDatabase TARGET = new MySqlContractDatabase(() -> targetWork, false);
    private final JdbcTemplate from = new JdbcTemplate(SOURCE.dataSource());
    private final JdbcTemplate to = new JdbcTemplate(TARGET.dataSource());

    @Test
    void retriesBothSidesOfTheCommitBoundaryAndDoesNotAcknowledgeALaterWrite() throws Exception {
        var f = new Move(0);
        from.update("INSERT INTO src0 VALUES(4,10,'one',0x00FF,'2026-02-01 08:09:10.123456')");
        from.update("INSERT INTO src0_events VALUES(1,'Product','4',NULL)");
        f.prepare();
        assertThat(f.run(BASELINE).rows()).isEqualTo(2);
        assertThat(to.queryForObject("SELECT HEX(data_bytes) FROM dst0", String.class)).isEqualTo("00FF");
        assertThat(to.queryForObject("SELECT MICROSECOND(changed_at) FROM dst0", Integer.class)).isEqualTo(123456);
        from.update("UPDATE src0 SET qty=20 WHERE sku_id=4");
        from.update("DELETE FROM src0_events");
        assertThatThrownBy(() -> f.run(REPLAY, at(2, () -> {
            throw new IllegalStateException("before commit");
        }))).hasMessageContaining("before commit");
        assertThat(f.quantity()).isEqualTo(10);
        assertThat(f.lag()).isEqualTo(2);
        assertThatThrownBy(() -> f.run(REPLAY, at(3, () -> {
            throw new IllegalStateException("lost ack");
        }))).hasMessageContaining("lost ack");
        assertThat(f.quantity()).isEqualTo(20);
        assertThat(to.queryForObject("SELECT COUNT(*) FROM dst0_events", Integer.class)).isZero();
        assertThat(f.lag()).isEqualTo(2);
        assertThatThrownBy(() -> to.update("UPDATE dst0 SET qty=90")).hasMessageContaining("fenced");
        assertThat(f.run(REPLAY, at(2, () -> from.update("UPDATE src0 SET qty=30 WHERE sku_id=4"))).owners()).isOne();
        assertThat(f.quantity()).isEqualTo(20);
        assertThat(f.lag()).isOne();
        assertThat(f.run(REPLAY).rows()).isOne();
        assertThat(f.quantity()).isEqualTo(30);
        assertThat(f.lag()).isZero();
        from.update("DELETE FROM src0 WHERE sku_id=4");
        assertThat(f.run(REPLAY).rows()).isZero();
        assertThat(f.run(REPLAY).status()).isEqualTo("NO_PENDING_KEYS_IN_SNAPSHOT");
        assertThat(to.queryForObject("SELECT COUNT(*) FROM dst0", Integer.class)).isZero();
    }

    @Test
    void refusesAnOccupiedDestinationAndKeepsItsOriginalRowsOnDiscard() throws Exception {
        var f = new Move(1);
        from.update("INSERT INTO src1 VALUES(5,10,'one',NULL,NULL)");
        to.update("INSERT INTO dst1 VALUES(9,9,'other',NULL,NULL)");
        f.prepare();
        assertThatThrownBy(() -> f.run(BASELINE)).hasMessageContaining("empty destination");
        assertThatThrownBy(() -> f.run(REPLAY)).hasMessageContaining("committed baseline");
        assertThatThrownBy(() -> to.update("DELETE FROM dst1")).hasMessageContaining("fenced");
        assertThat(f.run(DISCARD).rows()).isZero();
        assertThat(f.quantity()).isEqualTo(9);
        assertThat(to.update("UPDATE dst1 SET qty=8 WHERE sku_id=9")).isOne();
    }

    @Test
    void abortsOnUniqueCollisionAndSchemaDriftWithoutReplacingAnotherOwner() throws Exception {
        var f = new Move(2);
        from.update("INSERT INTO src2 VALUES(6,6,'old',NULL,NULL)");
        to.update("INSERT INTO dst2 VALUES(5,5,'neighbor',NULL,NULL)");
        f.prepare();
        f.run(BASELINE);
        from.update("UPDATE src2 SET external_id='neighbor' WHERE sku_id=6");
        assertThatThrownBy(() -> f.run(REPLAY)).isInstanceOf(SQLException.class).hasMessageContaining("Duplicate");
        assertThat(to.queryForList("SELECT external_id FROM dst2 ORDER BY sku_id", String.class))
                .containsExactly("neighbor", "old");
        assertThat(f.lag()).isOne();
        to.execute("ALTER TABLE dst2 ADD KEY unexpected(qty)");
        assertThatThrownBy(() -> f.run(REPLAY)).hasMessageContaining("definitions differ");
        to.execute("ALTER TABLE dst2 DROP INDEX unexpected");
        from.update("UPDATE src2 SET external_id='fixed' WHERE sku_id=6");
        f.run(REPLAY);
        assertThat(f.lag()).isZero();
        assertThat(to.queryForList("SELECT external_id FROM dst2 ORDER BY sku_id", String.class))
                .containsExactly("neighbor", "fixed");
        assertThat(f.run(DISCARD).rows()).isOne();
        assertThat(f.quantity()).isEqualTo(5);
    }

    @Test
    void boundsBaselineAndReplaysOneOwnerAtATimeWithNoPartialImport() throws Exception {
        var f = new Move(3);
        from.update("INSERT INTO src3 VALUES(7,1,'a',NULL,NULL),(11,2,'b',NULL,NULL),(6,3,'c',NULL,NULL)");
        f.prepare();
        f.properties.setMaxRows(2);
        assertThatThrownBy(() -> f.run(BASELINE)).hasMessageContaining("row budget");
        assertThat(to.queryForObject("SELECT COUNT(*) FROM dst3", Integer.class)).isZero();
        f.properties.setMaxRows(10);
        assertThat(f.run(BASELINE).rows()).isEqualTo(2);
        from.update("UPDATE src3 SET qty=qty+10");
        assertThat(f.run(REPLAY).owners()).isOne();
        assertThat(f.lag()).isOne();
        assertThat(f.run(REPLAY).owners()).isOne();
        assertThat(f.lag()).isZero();
        assertThat(to.queryForList("SELECT qty FROM dst3 ORDER BY sku_id", Integer.class)).containsExactly(11, 12);
        from.update("INSERT INTO emall_shard_delta(migration_id,owner_id,revision) VALUES(?,6,1)", f.id);
        assertThatThrownBy(() -> f.run(REPLAY)).hasMessageContaining("invalid owner");
        assertThat(to.queryForList("SELECT qty FROM dst3 ORDER BY sku_id", Integer.class)).containsExactly(11, 12);
    }

    private Runnable at(int boundary, Runnable fault) {
        var checks = new AtomicInteger();
        return () -> {
            if (checks.incrementAndGet() == boundary) {
                fault.run();
            }
        };
    }

    private final class Move {
        private final int shard;
        private final String id = UUID.randomUUID().toString();
        private final ShardBaseLayout layout;
        private final PhysicalShardPlacement target;
        private final ShardSwitchCheckProperties properties = new ShardSwitchCheckProperties();

        Move(int shard) {
            this.shard = shard;
            String src = "src" + shard;
            String dst = "dst" + shard;
            layout = new ShardBaseLayout(4, KeyHash.MODULO_V1, "source", 1, "region", "cell", Map.of(),
                    Map.of("product", new ShardBaseLayout.Table(src, 1), "outbox_event",
                            new ShardBaseLayout.Table(src + "_events", 1)));
            target = new PhysicalShardPlacement("destination", 1, "region", "cell",
                    Map.of("product", dst, "outbox_event", dst + "_events"));
            create(from, src);
            create(to, dst);
            properties.setEndpoints(List.of(endpoint(SOURCE, layout.placement(shard)), endpoint(TARGET, target)));
            properties.setSegmentRows(1);
        }

        private void create(JdbcTemplate db, String table) {
            db.execute("CREATE TABLE IF NOT EXISTS outbox_aggregate_sequence(aggregate_key VARCHAR(256) PRIMARY KEY,"
                    + "aggregate_version BIGINT)");
            db.execute("CREATE TABLE " + table + "(sku_id BIGINT PRIMARY KEY,qty INT,external_id VARCHAR(64) UNIQUE,"
                    + "data_bytes VARBINARY(100),changed_at TIMESTAMP(6) NULL)");
            db.execute("CREATE TABLE " + table + "_events(id BIGINT PRIMARY KEY,aggregate_type VARCHAR(32),"
                    + "aggregate_id VARCHAR(32),payload TEXT)");
        }

        private Endpoint endpoint(MySqlContractDatabase database, PhysicalShardPlacement placement) {
            var data = database.dataSource();
            var jdbc = new JdbcTemplate(data);
            var uuid = UUID.fromString(jdbc.queryForObject("SELECT @@GLOBAL.server_uuid", String.class));
            return new Endpoint("product", shard, placement, uuid, "127.0.0.1",
                    URI.create(data.getUrl().substring(5)).getPort(), "emall_contract", "root", data.getPassword());
        }

        private VirtualShardPlacement migration(ShardMigrationState state) {
            return new VirtualShardPlacement("product", shard, 2, 1, state, layout.placement(shard),
                    state == ShardMigrationState.ROLLED_BACK ? null : target, null, Instant.EPOCH, id);
        }

        private void prepare() throws Exception {
            var verifier = new MySqlShardSwitchVerifier(properties);
            var placement = migration(ShardMigrationState.PREPARING);
            verifier.sourceFence(placement, layout).run(SharedShardFence.Action.INSTALL, () -> {
            });
            assertThat(run(PREPARE).status()).isEqualTo("FROZEN");
        }

        private SharedShardCopy.Result run(SharedShardCopy.Action action) throws SQLException {
            return run(action, () -> {
            });
        }

        private SharedShardCopy.Result run(SharedShardCopy.Action action, Runnable verify) throws SQLException {
            var state = switch (action) {
                case PREPARE -> ShardMigrationState.PREPARING;
                case BASELINE -> ShardMigrationState.COPYING;
                case REPLAY -> ShardMigrationState.CATCHING_UP;
                case DISCARD -> ShardMigrationState.ROLLED_BACK;
            };
            return new MySqlShardSwitchVerifier(properties).copy(migration(state), layout).run(action, verify);
        }

        private int lag() {
            return from.queryForObject(
                    "SELECT SUM(revision-applied_revision) FROM emall_shard_delta WHERE migration_id=?", Integer.class,
                    id);
        }

        private int quantity() {
            return to.queryForObject("SELECT qty FROM dst" + shard, Integer.class);
        }
    }
}
