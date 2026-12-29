package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.PlacementTestClock;
import com.emall.common.sharding.ShardAccessMode;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
                "spring.datasource.hikari.connection-timeout=1000",
                "emall.internal.operations-token=route-contract-token"})
@DirtiesContext
class ShardWitnessMySqlIT extends ShardWitnessRecoveryContract {
    @Autowired
    VirtualShardMigrationService migrations;
    @Autowired
    VirtualShardVersionWitness witness;
    @TempDir
    static Path directoryWork;
    @TempDir
    static Path witnessWork;
    @RegisterExtension
    static final MySqlContractDatabase DIRECTORY = new MySqlContractDatabase(() -> directoryWork, false);
    @RegisterExtension
    static final MySqlContractDatabase WITNESS = new MySqlContractDatabase(() -> witnessWork, false);

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> DIRECTORY.dataSource().getUrl());
        registry.add("spring.datasource.username", () -> DIRECTORY.dataSource().getUsername());
        registry.add("spring.datasource.password", () -> DIRECTORY.dataSource().getPassword());
        registry.add("emall.routing.witness.url", () -> WITNESS.dataSource().getUrl());
        registry.add("emall.routing.witness.username", () -> WITNESS.dataSource().getUsername());
        registry.add("emall.routing.witness.password", () -> WITNESS.dataSource().getPassword());
    }

    @BeforeAll
    static void initialize() {
        var db = WITNESS.dataSource();
        WitnessFixture.initialize(db.getUrl(), db.getUsername(), db.getPassword(), "lost", "rewound", "race", "outage",
                "read-only-witness");
    }

    @Test
    void readableButFencedWitnessCannotIssuePermitsOrRepairEvidence() throws Exception {
        String ns = "read-only-witness";
        var base = witness.baseline(ns, 17);
        var target = new PhysicalShardPlacement("emall_order_08", 8, "remote", "cell-b",
                java.util.Map.of("orders", "orders_00"));
        var head = migrations.start(ns, 17, base, target, 1L, "planned-cutover");
        var local = WITNESS.dataSource();
        try (var admin = local.getConnection("root", local.getPassword()); var stmt = admin.createStatement()) {
            stmt.execute("SET GLOBAL super_read_only=ON");
            try {
                assertThat(new JdbcTemplate(local).queryForObject(
                        "SELECT mapping_version FROM shard_witness_head WHERE namespace=? AND virtual_shard=17",
                        Long.class, ns)).isEqualTo(head.mappingVersion());
                assertUnavailable(ns);
                assertThatThrownBy(() -> witness.baseline(ns, 17)).isInstanceOf(BusinessException.class);
                assertThatThrownBy(() -> witness.recovery(ns, 17, head.mappingVersion()))
                        .isInstanceOf(BusinessException.class);
            } finally {
                stmt.execute("SET GLOBAL read_only=OFF");
            }
        }
        assertThat(witness.baseline(ns, 17)).isEqualTo(base);
        assertThat(witness.recovery(ns, 17, head.mappingVersion()).getMappingVersion())
                .isEqualTo(head.mappingVersion());
        assertThat(client(WitnessFixture.properties(), Duration.ofSeconds(5)).resolve(ns, 17, ShardAccessMode.WRITE))
                .isEqualTo(head);
    }

    @Test
    void staleWritePermissionExpiresWhenEitherIndependentDatabaseGoesOffline(@LocalServerPort int port)
            throws Exception {
        String ns = "outage";
        var dir = new JdbcTemplate(DIRECTORY.dataSource());
        var wit = new JdbcTemplate(WITNESS.dataSource());
        assertThat(dir.queryForObject("SELECT @@server_uuid", String.class))
                .isNotEqualTo(wit.queryForObject("SELECT @@server_uuid", String.class));
        var base = client(WitnessFixture.properties(), Duration.ofSeconds(5)).resolve(ns, 17, ShardAccessMode.WRITE);
        var target = new PhysicalShardPlacement("emall_order_08", 8, "remote", "cell-b",
                java.util.Map.of("orders", "orders_00"));
        var started = migrations.start(ns, 17, base.primary(), target, base.mappingVersion(), "outage-drill");
        for (var failed : java.util.List.of(WITNESS, DIRECTORY)) {
            var healthy = failed == WITNESS ? dir : wit;
            var clock = new PlacementTestClock();
            var ttl = Duration.ofMillis(250);
            var client =
                    clock.client("http://localhost:" + port, "route-contract-token", WitnessFixture.properties(), ttl);
            var coordinate = client.resolve(ns, 17, ShardAccessMode.WRITE);
            assertThat(coordinate.mappingVersion()).isEqualTo(started.mappingVersion())
                    .isGreaterThan(base.mappingVersion());
            assertThat(coordinate.migrationTarget()).isEqualTo(target);
            var snapshot = client.activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE);
            assertThat(snapshot).isNotEmpty();
            var db = failed.dataSource();
            try (var admin = db.getConnection("root", db.getPassword()); var sql = admin.createStatement()) {
                sql.execute("SET GLOBAL offline_mode=ON");
                try {
                    assertThat(healthy.queryForObject("SELECT 1", Integer.class)).isOne();
                    assertUnavailable(ns);
                    clock.advance(ttl.minusNanos(1));
                    assertThat(client.resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(coordinate);
                    assertThat(client.activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE))
                            .isEqualTo(snapshot);
                    clock.advance(Duration.ofNanos(1));
                    assertThatThrownBy(() -> client.resolve(ns, 17, ShardAccessMode.WRITE))
                            .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
                    assertThatThrownBy(() -> client.activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE))
                            .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
                } finally {
                    sql.execute("SET GLOBAL offline_mode=OFF");
                }
            }
            long recoveryStart = System.nanoTime();
            org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(15)).ignoreException(BusinessException.class)
                    .until(() -> {
                        assertThat(client.resolve(ns, 17, ShardAccessMode.WRITE)).isEqualTo(coordinate);
                        assertThat(client.activePhysicalPlacements(ns, "orders", ShardAccessMode.WRITE))
                                .isEqualTo(snapshot);
                        return true;
                    });
            System.out.printf("WITNESS_RECOVERY offline=%s recoveredMs=%d%n",
                    failed == WITNESS ? "witness" : "directory",
                    Duration.ofNanos(System.nanoTime() - recoveryStart).toMillis());
        }
    }

    @Test
    void attachmentCannotRewriteExistingHeadsOrNamespace() throws Exception {
        String ns = "least-privilege";
        String account = "'layout_attacher'@'%'";
        var source = WITNESS.dataSource();
        try (var root = source.getConnection("root", source.getPassword()); var sql = root.createStatement()) {
            String db = "`" + root.getCatalog() + "`.";
            sql.execute("INSERT INTO shard_witness_namespace(namespace,virtual_shard_count)"
                    + " VALUES ('least-privilege',4096)");
            sql.execute("CREATE USER " + account + " IDENTIFIED BY 'test_attach_only'");
            sql.execute("GRANT SELECT ON " + db + "shard_witness_namespace TO " + account);
            sql.execute("GRANT SELECT ON " + db + "shard_witness_head TO " + account);
            sql.execute("GRANT SELECT,INSERT ON " + db + "shard_witness_layout TO " + account);
        }
        var witness = new VirtualShardVersionWitness(source.getUrl(), "layout_attacher", "test_attach_only",
                DIRECTORY.dataSource().getUrl(),
                new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        try {
            witness.enroll(ns, WitnessFixture.layout(), java.util.List.of(), true, "a".repeat(64));
            org.assertj.core.api.Assertions.assertThat(witness.verify(ns, 17, 4096, java.util.List.of()))
                    .isEqualTo(WitnessFixture.layout().fingerprint());
            try (var scoped = source.getConnection("layout_attacher", "test_attach_only");
                    var sql = scoped.createStatement()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> sql.executeUpdate(
                        "UPDATE shard_witness_namespace SET virtual_shard_count=1 WHERE namespace='least-privilege'"))
                        .isInstanceOf(java.sql.SQLException.class);
                org.assertj.core.api.Assertions
                        .assertThatThrownBy(() -> sql.executeUpdate(
                                "UPDATE shard_witness_head SET mapping_version=1 WHERE namespace='least-privilege'"))
                        .isInstanceOf(java.sql.SQLException.class);
            }
        } finally {
            witness.close();
        }
    }
}
