package com.emall.common.task;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class ShardBacklogMySqlIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);

    @Test
    void backlogProgressesDespiteAMissingTableAndAWorkerLostBeforeCommit() throws Exception {
        boolean large = Boolean.getBoolean("emall.integration.large-shard-drill");
        int databases = large ? 16 : 2;
        int tables = large ? 64 : 8;
        int total = databases * tables;
        var db = MYSQL.dataSource();
        new ResourceDatabasePopulator(new FileSystemResource(
                Path.of("..", "order", "src", "main", "resources", "db", "migration", "V2__scheduled_task_lock.sql")))
                .execute(db);
        try (var admin = DriverManager.getConnection(db.getUrl(), "root", db.getPassword());
                var ddl = admin.createStatement()) {
            for (int d = 0; d < databases; d++) {
                String schema = String.format(Locale.ROOT, "emall_page_%02d", d);
                ddl.execute("CREATE DATABASE " + schema);
                ddl.execute("GRANT SELECT, UPDATE ON " + schema + ".* TO 'contract_user'@'%'");
            }
            for (int key = 0; key < total; key++) {
                String target = target(key, databases);
                ddl.execute("CREATE TABLE " + target + " (id INT PRIMARY KEY, effects INT NOT NULL) ENGINE=InnoDB");
                ddl.executeUpdate("INSERT INTO " + target + " VALUES (1,0)");
            }
            try (var count = ddl.executeQuery("SELECT COUNT(*) FROM information_schema.tables "
                    + "WHERE LEFT(table_schema,11)='emall_page_' AND ENGINE='InnoDB'")) {
                assertThat(count.next()).isTrue();
                assertThat(count.getInt(1)).isEqualTo(total);
            }
            int unavailable = ShardBacklogWorker.PAGE;
            String broken = target(unavailable, databases);
            ddl.execute("RENAME TABLE " + broken + " TO " + broken + "_offline");
            Set<Integer> completed = ConcurrentHashMap.newKeySet();
            try (var survivor = new ShardBacklogWorker(db, databases, tables)) {
                assertThat(survivor.routing.writablePhysicalKeys(ShardBacklogWorker.TABLE)).hasSize(total);
                var child = startChild(db, databases, tables);
                try {
                    waitForCheckpoint(child);
                    assertThat(survivor.read(0)).as("Foreground read does not see the stalled transaction").isZero();
                    assertThat(survivor.page(lease -> drain(survivor, completed, lease)))
                            .as("Another worker cannot enter the live lease").isEqualTo(ShardBacklogWorker.PAGE - 1);
                    assertThat(completed).doesNotContain(0);
                } finally {
                    child.destroyForcibly();
                    assertThat(child.waitFor(15, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(survivor.read(0)).as("Uncommitted effect rolled back after process exit").isZero();
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (survivor.jdbc.queryForObject(
                        "SELECT COUNT(*) FROM scheduled_task_lock " + "WHERE locked_until>CURRENT_TIMESTAMP(6)",
                        Integer.class) != 0 && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                try (var helper = new ShardBacklogWorker(db, databases, tables)) {
                    ConcurrentShardDrain.measure(survivor, helper, completed, total, unavailable);
                }
                assertThat(completed).hasSize(total - 1).contains(0).doesNotContain(unavailable);
            }
            ddl.execute("RENAME TABLE " + broken + "_offline TO " + broken);
            try (var restarted = new ShardBacklogWorker(db, databases, tables)) {
                for (int round = 0; round < total / ShardBacklogWorker.PAGE && completed.size() < total; round++) {
                    restarted.page(lease -> drain(restarted, completed, lease));
                }
                assertThat(completed).hasSize(total);
                for (int key = 0; key < total; key++) {
                    assertThat(restarted.read(key)).as("Committed effect on physical target %s", key).isOne();
                }
            }
        }
    }

    static int drain(ShardBacklogWorker worker, Set<Integer> completed,
            PartitionedShardWorkCoordinator.PartitionLease lease) {
        int changed = worker.drain(lease);
        if (changed != 0) {
            assertThat(completed.add(lease.shardIndex())).as("Repeated effect").isTrue();
        }
        return changed;
    }

    private static String target(int key, int databases) {
        return String.format(Locale.ROOT, "emall_page_%02d.pending_%02d", key % databases, key / databases);
    }

    private static Process startChild(DriverManagerDataSource db, int databases, int tables) throws Exception {
        var args = work.resolve("classpath.args");
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-cp\n\"" + cp.replace('\\', '/') + "\"\n");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                ShardBacklogWorker.class.getName(), work.toString(), String.valueOf(databases), String.valueOf(tables));
        child.environment().put("CONTRACT_DB_URL", db.getUrl());
        child.environment().put("CONTRACT_DB_USER", db.getUsername());
        child.environment().put("CONTRACT_DB_PASSWORD", db.getPassword());
        return child.redirectErrorStream(true).redirectOutput(work.resolve("child.log").toFile()).start();
    }

    private static void waitForCheckpoint(Process child) throws Exception {
        var marker = work.resolve("leased");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        while (child.isAlive() && !Files.exists(marker) && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertThat(Files.exists(marker) && child.isAlive())
                .as("Worker before commit: %s", Files.readString(work.resolve("child.log"))).isTrue();
    }
}
