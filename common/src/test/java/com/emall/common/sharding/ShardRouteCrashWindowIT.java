package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

class ShardRouteCrashWindowIT {
    private static final int CRASH = 73;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void distinguishesAnOrphanFromACommittedOwnerAfterProcessDeath(boolean afterCommit, @TempDir Path temp)
            throws Exception {
        var args = temp.resolve("args");
        String cp = System.getProperty("java.class.path").replace('\\', '/');
        Files.writeString(args, "-cp \"" + cp + "\"");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                ShardRouteCrashWindowIT.class.getName(), temp.toString(), Boolean.toString(afterCommit))
                .redirectErrorStream(true).redirectOutput(temp.resolve("child.log").toFile()).start();
        try {
            assertThat(process.waitFor(45, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).as(Files.readString(temp.resolve("child.log"))).isEqualTo(CRASH);
        } finally {
            process.destroyForcibly();
        }
        assertThat(Files.readString(temp.resolve("directory"))).isEqualTo("2001:null");
        assertThat(new JdbcTemplate(database(temp)).queryForObject("SELECT COUNT(*) FROM orders", Integer.class))
                .isEqualTo(afterCommit ? 1 : 0);
    }

    public static void main(String[] args) {
        Path temp = Path.of(args[0]);
        boolean after = Boolean.parseBoolean(args[1]);
        var db = database(temp);
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE orders (id BIGINT PRIMARY KEY)");
        // An independently acknowledged directory write survives the business process.
        var directory = new InMemoryShardRouteDirectory() {
            @Override
            public java.util.Optional<ShardRouteRecord> changeExpiryIfCurrent(ShardRouteRecord expected,
                    Instant expiry) {
                var result = super.changeExpiryIfCurrent(expected, expiry);
                result.ifPresent(this::record);
                return result;
            }

            @Override
            public ShardRouteRecord reserveIfAbsent(String namespace, String hash, long key, Instant expiry) {
                var route = super.reserveIfAbsent(namespace, hash, key, expiry);
                record(route);
                return route;
            }

            private void record(ShardRouteRecord route) {
                try {
                    Files.writeString(temp.resolve("directory"), route.shardKey() + ":" + route.expiresAt());
                } catch (IOException ex) {
                    throw new UncheckedIOException(ex);
                }
            }
        };
        var index = new ShardRouteIndex(null, true, directory, new ShardRouteDirectoryProperties(), Clock.systemUTC());
        new TransactionTemplate(new DataSourceTransactionManager(db)).executeWithoutResult(ignored -> {
            sql.update("INSERT INTO orders VALUES (1001)");
            index.bindUniqueTransactional("order-id", "1001", 2001);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void beforeCommit(boolean readOnly) {
                    if (!after) {
                        Runtime.getRuntime().halt(CRASH);
                    }
                }

                @Override
                public void afterCommit() {
                    Runtime.getRuntime().halt(CRASH);
                }
            });
        });
    }

    private static DriverManagerDataSource database(Path dir) {
        return new DriverManagerDataSource("jdbc:h2:file:" + dir.resolve("business") + ";WRITE_DELAY=0", "sa", "");
    }
}
