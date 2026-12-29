package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRouteRecord;
import com.emall.routing.RequestRouteMigration.Batch;
import com.emall.routing.RequestRouteMigration.Entry;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(properties = {"spring.flyway.enabled=true", "spring.cloud.nacos.discovery.enabled=false",
        "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false"})
@DirtiesContext
class RequestRouteMigrationIT {
    @TempDir
    static Path database;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> database, false);
    @Autowired
    private RequestRouteMigration migration;
    @Autowired
    private ShardRouteService directory;
    @Autowired
    private ObjectMapper json;

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        properties.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        properties.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
    }

    @Test
    void dryRunAndPackagedCommandPreserveTheOriginalBusinessDeadlineAcrossRepeatedImports(@TempDir Path work)
            throws Exception {
        var hash = ShardRouteIndex.lookupHash("historical");
        var permanent = directory.bind("order-request", hash, 1001, null, true);
        var order = entry("order-request", "historical", 1001, 10, permanent);
        var payment = entry("payment-request", "missing", 1002, 20, null);
        var expired = entry("inventory-reservation", "expired", 1003, 40, null);
        var file = work.resolve("requests.json");
        json.writeValue(file.toFile(), new Batch("R-123", List.of(order, payment, expired)));
        String approval = digest(file);
        assertThat(migration.run(file, approval, false))
                .isEqualTo(new RequestRouteMigration.Result("R-123", false, 1, 1, 0, 1));
        assertThat(directory.resolve(order.namespace(), hash)).contains(permanent);
        assertThat(directory.resolve(payment.namespace(), payment.lookupHash())).isEmpty();
        runCommand(work, file, approval);
        var converted = directory.resolve(order.namespace(), hash).orElseThrow();
        assertThat(converted.expiresAt()).isEqualTo(order.expiresAt());
        assertThat(converted.version()).isEqualTo(permanent.version() + 1);
        var inserted = directory.resolve(payment.namespace(), payment.lookupHash()).orElseThrow();
        assertThat(inserted.expiresAt()).isEqualTo(payment.expiresAt());
        assertThat(inserted.shardKey()).isEqualTo(payment.shardKey());
        assertThat(migration.run(file, approval, true))
                .isEqualTo(new RequestRouteMigration.Result("R-123", true, 0, 0, 2, 1));
        assertThat(directory.resolve(order.namespace(), hash)).contains(converted);
        assertThat(directory.resolve(payment.namespace(), payment.lookupHash())).contains(inserted);
        assertThat(directory.resolve(expired.namespace(), expired.lookupHash())).isEmpty();
        var live = directory.publish(order.namespace(), hash, order.shardKey(), order.expiresAt().plusSeconds(100));
        migration.run(file, approval, true);
        assertThat(directory.resolve(order.namespace(), hash)).contains(live);
    }

    @Test
    void aChangedRevisionOrOwnerRollsBackTheEntireBatch(@TempDir Path work) throws Exception {
        var hash = ShardRouteIndex.lookupHash("changed");
        var before = directory.bind("payment-request", hash, 91, null, true);
        var conflict = entry("payment-request", "changed", 91, 10, before);
        var other = entry("inventory-reservation", "rollback", 92, 1, null);
        var file = work.resolve("requests.json");
        json.writeValue(file.toFile(), new Batch("R-124", List.of(other, conflict)));
        String approval = digest(file);
        assertThat(migration.run(file, approval, false).missing()).isOne();
        for (long owner : new long[]{91, 93}) {
            var latest = directory.bind(conflict.namespace(), hash, owner, null, false);
            assertThatThrownBy(() -> migration.run(file, approval, true)).hasMessageContaining("revision");
            assertThat(directory.resolve(conflict.namespace(), hash)).contains(latest);
            assertThat(directory.resolve(other.namespace(), other.lookupHash())).isEmpty();
        }
    }

    @Test
    void anExpiredBindingIsNotEvidenceThatARequestWasNeverAssigned(@TempDir Path work) throws Exception {
        var candidate = entry("inventory-reservation", "retired", 51, 1, null);
        var file = work.resolve("requests.json");
        json.writeValue(file.toFile(), new Batch("R-126", List.of(candidate)));
        var approval = digest(file);
        assertThat(migration.run(file, approval, false).missing()).isOne();
        var old =
                directory.bind(candidate.namespace(), candidate.lookupHash(), 52, Instant.now().minusSeconds(10), true);
        assertThat(directory.resolve(candidate.namespace(), candidate.lookupHash())).isEmpty();
        assertThatThrownBy(() -> migration.run(file, approval, false)).hasMessageContaining("revision");
        assertThatThrownBy(() -> migration.run(file, approval, true)).hasMessageContaining("revision");
        var claimed =
                directory.reserveIfAbsent(candidate.namespace(), candidate.lookupHash(), 53, candidate.expiresAt());
        assertThat(claimed.version()).isEqualTo(old.version() + 1);
    }

    @Test
    void rejectsUnapprovedAmbiguousAndMisconfiguredManifestsBeforeWriting(@TempDir Path work) throws Exception {
        var row = entry("order-request", "approved", 20, 2, null);
        var file = work.resolve("requests.json");
        json.writeValue(file.toFile(), new Batch("R-125", List.of(row)));
        assertThatThrownBy(() -> migration.run(file, "0".repeat(64), true)).hasMessageContaining("digest");
        var differentPolicy = new Entry(row.namespace(), row.lookupHash(), row.shardKey(), row.businessCreatedAt(),
                row.expiresAt().plusSeconds(1), null);
        for (var batch : List.of(new Batch("bad", List.of(row, row)), new Batch("bad", List.of(differentPolicy)),
                new Batch("bad", List.of(entry("user-mobile", "mobile", 3, 1, null))),
                new Batch("bad", java.util.Collections.nCopies(101, row)))) {
            json.writeValue(file.toFile(), batch);
            assertThatThrownBy(() -> migration.run(file, digest(file), true)).hasMessageContaining("invalid request");
        }
        for (var value : List.of("{\"changeId\":\"a\",\"changeId\":\"b\"}", "{} {}", "{\"unknown\":true}")) {
            Files.writeString(file, value);
            assertThatThrownBy(() -> migration.run(file, digest(file), true)).isInstanceOf(java.io.IOException.class);
        }
        assertThat(directory.resolve(row.namespace(), row.lookupHash())).isEmpty();
    }

    @Test
    void rejectsCoercedOwnerIdsEvenWhenTheDigestMatches(@TempDir Path work) throws Exception {
        var row = entry("payment-request", "numeric-owner", 20, 2, null);
        ObjectNode batch = json.valueToTree(new Batch("R-126", List.of(row)));
        var owner = (ObjectNode) batch.path("entries").get(0);
        var file = work.resolve("owners.json");
        for (var token : List.of("20.9", "2e1", "\"20\"")) {
            owner.set("shardKey", json.readTree(token));
            json.writeValue(file.toFile(), batch);
            assertThatThrownBy(() -> migration.run(file, digest(file), true)).as("owner %s", token)
                    .isInstanceOf(java.io.IOException.class);
            assertThat(directory.resolve(row.namespace(), row.lookupHash())).isEmpty();
        }
    }

    private Entry entry(String namespace, String key, long owner, int age, ShardRouteRecord prior) {
        var created = Instant.now().minus(Duration.ofDays(age)).truncatedTo(ChronoUnit.MICROS);
        return new Entry(namespace, ShardRouteIndex.lookupHash(key), owner, created, created.plus(Duration.ofDays(30)),
                prior);
    }

    private String digest(Path file) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    private void runCommand(Path work, Path file, String digest) throws Exception {
        var jar = Path.of("target", "routing-0.1.0-SNAPSHOT.jar").toAbsolutePath();
        var log = work.resolve("command.log");
        var app = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx256m",
                "-XX:ActiveProcessorCount=2", "-jar", jar.toString(), "request-routes", "apply", file.toString(),
                digest).directory(work.toFile());
        app.environment().put("SPRING_DATASOURCE_URL", MYSQL.dataSource().getUrl());
        app.environment().put("SPRING_DATASOURCE_USERNAME", MYSQL.dataSource().getUsername());
        app.environment().put("SPRING_DATASOURCE_PASSWORD", MYSQL.dataSource().getPassword());
        var process = app.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(90, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(log)).isZero();
            assertThat(Files.readString(log)).contains("R-123", "applied=true", "expired=1");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly().waitFor(10, TimeUnit.SECONDS);
            }
        }
    }
}
