package com.emall.common.task;

import com.emall.common.sharding.DefaultShardRoutingOperations;
import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingProperties;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

final class ShardBacklogWorker implements AutoCloseable {
    static final String TABLE = "pending";
    static final int PAGE = 8;
    final HikariDataSource pool;
    final JdbcTemplate jdbc;
    final DefaultShardRoutingOperations routing;
    private final PartitionedShardWorkCoordinator coordinator;

    ShardBacklogWorker(DriverManagerDataSource db, int databases, int tables) throws Exception {
        var config = new HikariConfig();
        config.setDataSource(db);
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(2000);
        pool = new HikariDataSource(config);
        try {
            jdbc = new JdbcTemplate(pool);
            jdbc.setQueryTimeout(5);
            var layout = new ShardRoutingProperties();
            layout.setEnabled(true);
            layout.setDatabasePrefix("emall_page");
            layout.setDatabaseShardCount(databases);
            layout.setVirtualShardCount(databases * tables);
            layout.setTables(Map.of(TABLE, new ShardRoutingProperties.TableRule(TABLE, tables)));
            routing = new DefaultShardRoutingOperations(layout);
            coordinator = new PartitionedShardWorkCoordinator(routing, TaskLeaseDatabaseContract.worker(pool));
        } catch (Exception failure) {
            pool.close();
            throw failure;
        }
    }

    int page(PartitionedShardWorkCoordinator.ShardPartitionTask task) {
        return coordinator.execute("drain", TABLE, PAGE, Duration.ofSeconds(3), task);
    }

    static String target() {
        var shard = ShardContext.current().orElseThrow();
        return shard.databaseName() + "." + shard.resolveTableName(TABLE);
    }

    int read(int key) {
        return routing.executeRead(TABLE, key,
                () -> jdbc.queryForObject("SELECT effects FROM " + target() + " WHERE id=1", Integer.class));
    }

    int drain(PartitionedShardWorkCoordinator.PartitionLease lease) {
        lease.requireValid();
        return jdbc.update("UPDATE " + target() + " SET effects=effects+1 WHERE id=1 AND effects=0");
    }

    @Override
    public void close() {
        coordinator.close();
        pool.close();
    }

    public static void main(String[] args) throws Exception {
        var db = new DriverManagerDataSource(System.getenv("CONTRACT_DB_URL"), System.getenv("CONTRACT_DB_USER"),
                System.getenv("CONTRACT_DB_PASSWORD"));
        try (var worker = new ShardBacklogWorker(db, Integer.parseInt(args[1]), Integer.parseInt(args[2]))) {
            worker.page(lease -> {
                try (var connection = worker.pool.getConnection(); var write = connection.createStatement()) {
                    connection.setAutoCommit(false);
                    lease.requireValid();
                    if (write.executeUpdate("UPDATE " + target() + " SET effects=effects+1 WHERE id=1") != 1) {
                        throw new IllegalStateException("Missing pending work");
                    }
                    Files.createFile(Path.of(args[0]).resolve("leased"));
                    TimeUnit.SECONDS.sleep(90);
                    throw new AssertionError("Expected the worker process to be terminated before commit");
                } catch (Exception failure) {
                    throw new IllegalStateException(failure);
                }
            });
        }
    }
}
