package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.WorkerWindowAuthority.Window;
import com.emall.testsupport.LocalMySql;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
class DirectoryBackupRestoreIT {
    private static final String DATABASE = "emall_contract";
    private static final String ORDER = "1".repeat(64);
    private static final String REQUEST = "2".repeat(64);
    private static final String MOBILE = "3".repeat(64);
    private static final String PAYMENT = "4".repeat(64);
    private final Path home = Path.of(System.getProperty("emall.mysql.home")).toAbsolutePath();
    @TempDir
    Path work;

    @Test
    void restoreOfflineToTheExactCommittedBusinessKeyBoundary() throws Exception {
        Path dump = work.resolve("snapshot.sql");
        Path archived = work.resolve("archived.bin");
        Position start;
        Position stop;
        Snapshot expected;
        Instant expiry = Instant.now().plusSeconds(3600);
        try (var source = instance("source")) {
            source.start();
            var node = new DirectoryMySqlNode(source);
            Flyway.configure().dataSource(node.app).locations("classpath:db/migration").load().migrate();
            node.tx.executeWithoutResult(s -> {
                node.routes.bind("order-id", ORDER, 17, null, true);
                node.routes.reserveIfAbsent("order-request", REQUEST, 31, expiry);
                node.routes.bind("user-mobile", MOBILE, 71, null, true);
            });
            // This drill owns the only writer. Assert that no commit crossed the snapshot.
            start = position(node);
            client("mysqldump", source, node, null, dump, "--single-transaction", "--no-tablespaces",
                    "--set-gtid-purged=OFF", DATABASE);
            assertThat(position(node)).isEqualTo(start);
            node.tx.executeWithoutResult(s -> {
                assertThat(node.routes.removeIfOwned("order-id", ORDER, 17, 1L)).isTrue();
                node.routes.bind("payment-id", PAYMENT, 43, null, true);
                var request = node.routes.resolve("order-request", REQUEST).orElseThrow();
                assertThat(node.routes.changeExpiryIfCurrent(request, null)).isPresent();
                assertThat(node.routes.releaseErasedMobile(MOBILE, 71)).isTrue();
                long now = System.currentTimeMillis();
                node.routes.reserveWorkerWindow(new Window(77, UUID.randomUUID(), now, now + 300_000));
            });
            expected = snapshot(node);
            stop = position(node);
            assertThat(stop.file()).isEqualTo(start.file());
            assertThat(stop.offset()).isGreaterThan(start.offset());
            node.tx.executeWithoutResult(s -> node.routes.bind("payment-id", PAYMENT, 999, null, false));
            assertThat(snapshot(node)).isNotEqualTo(expected);
            node.admin.execute("FLUSH BINARY LOGS");
            Path log = Path.of(node.string("SELECT @@GLOBAL.log_bin_basename")).resolveSibling(start.file());
            Files.copy(log, archived);
        }

        Path replay = work.resolve("replay.sql");
        run("mysqlbinlog", null, null, replay,
                List.of("--start-position=" + start.offset(), "--stop-position=" + stop.offset(), archived.toString()));
        try (var target = instance("replacement")) {
            target.start();
            var node = new DirectoryMySqlNode(target);
            client("mysql", target, node, dump, null, "--binary-mode", DATABASE);
            var stale = snapshot(node);
            assertThat(stale.routes()).hasSameSizeAs(expected.routes()).isNotEqualTo(expected.routes());
            assertThat(stale.fences()).isNotEqualTo(expected.fences());
            assertThat(stale.windows()).hasSize(1024).isNotEqualTo(expected.windows());
            client("mysql", target, node, replay, null, "--binary-mode", DATABASE);
            assertThat(snapshot(node)).as("Every route, owner fence and worker window at the cut").isEqualTo(expected);
            long now = System.currentTimeMillis();
            var conflict = new Window(77, UUID.randomUUID(), now, now + 60_000);
            assertThatThrownBy(() -> node.tx.executeWithoutResult(s -> node.routes.reserveWorkerWindow(conflict)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFLICT));
            node.tx.executeWithoutResult(s -> {
                assertThat(node.routes.resolve("order-id", ORDER)).isEmpty();
                assertThat(node.routes.resolve("user-mobile", MOBILE)).isEmpty();
                assertThat(node.routes.resolve("payment-id", PAYMENT).orElseThrow().shardKey()).isEqualTo(43);
                var retained = node.routes.resolve("order-request", REQUEST).orElseThrow();
                assertThat(retained.shardKey()).isEqualTo(31);
                assertThat(retained.version()).isEqualTo(2);
                assertThat(retained.expiresAt()).isNull();
            });
            assertThatThrownBy(() -> node.tx.execute(s -> node.routes.bind("user-mobile", MOBILE, 71, null, true)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        }
    }

    private LocalMySql instance(String name) throws Exception {
        return new LocalMySql(home, Files.createDirectory(work.resolve(name)), DATABASE, "app");
    }

    private Position position(DirectoryMySqlNode node) {
        return node.admin.queryForObject("SHOW BINARY LOG STATUS",
                (r, n) -> new Position(r.getString("File"), r.getLong("Position")));
    }

    private Snapshot snapshot(DirectoryMySqlNode node) {
        return new Snapshot(node.admin.queryForList("SELECT * FROM global_shard_route ORDER BY route_id"),
                node.admin.queryForList("SELECT * FROM user_mobile_owner_fence ORDER BY user_id"),
                node.admin.queryForList("SELECT * FROM snowflake_worker_window ORDER BY worker_id"));
    }

    private void client(String tool, LocalMySql db, DirectoryMySqlNode node, Path input, Path output, String... flags)
            throws Exception {
        var args = new ArrayList<>(
                List.of("--protocol=TCP", "--host=127.0.0.1", "--port=" + node.string("SELECT @@port"), "--user=root"));
        args.addAll(List.of(flags));
        run(tool, db.password(), input, output, args);
    }

    private void run(String tool, String password, Path input, Path output, List<String> flags) throws Exception {
        String suffix = System.getProperty("os.name").startsWith("Windows") ? ".exe" : "";
        var args = new ArrayList<>(List.of(home.resolve("bin").resolve(tool + suffix).toString(), "--no-defaults"));
        args.addAll(flags);
        Path errors = work.resolve(tool + ".err");
        var command = new ProcessBuilder(args).redirectError(errors.toFile());
        if (password != null) {
            command.environment().put("MYSQL_PWD", password);
        }
        if (input != null) {
            command.redirectInput(input.toFile());
        }
        command.redirectOutput(
                output == null ? ProcessBuilder.Redirect.DISCARD : ProcessBuilder.Redirect.to(output.toFile()));
        var process = command.start();
        try {
            assertThat(process.waitFor(60, TimeUnit.SECONDS)).as("%s completed", tool).isTrue();
            assertThat(process.exitValue()).as("%s: %s", tool, Files.readString(errors)).isZero();
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            }
        }
    }

    private record Position(String file, long offset) {
    }

    private record Snapshot(List<Map<String, Object>> routes, List<Map<String, Object>> fences,
            List<Map<String, Object>> windows) {
    }
}
