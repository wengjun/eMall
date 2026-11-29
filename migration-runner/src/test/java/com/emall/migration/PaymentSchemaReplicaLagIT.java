package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.LocalMySql;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
class PaymentSchemaReplicaLagIT {
    private static final String SCHEMA = "emall_payment";
    private static final String HISTORY = "payment_migration_history";
    private static final String LIVE = "payment_channel_statement";

    @Test
    void primaryCanFinishAnExpandBeforeAReadableReplicaHasAppliedIt(@TempDir Path work) throws Exception {
        Path home = Path.of(System.getProperty("emall.mysql.home"));
        String scripts = "filesystem:" + Path.of("../payment/src/main/resources/db/migration").toRealPath();
        try (var source = new LocalMySql(home, Files.createDirectory(work.resolve("primary")), SCHEMA, "app");
                var replica = new LocalMySql(home, Files.createDirectory(work.resolve("replica")), SCHEMA, "app")) {
            source.start(51);
            replica.start(52);
            replica.follow(source);
            var primary = app(source);
            var secondary = app(replica);
            var sourceSql = new JdbcTemplate(primary);
            var replicaSql = new JdbcTemplate(secondary);
            var sourceAdmin = admin(source);
            var replicaAdmin = admin(replica);
            Flyway.configure().dataSource(primary).locations(scripts).table(HISTORY).target("14").load().migrate();
            insert(primary, 1, 1024);
            assertThat(waitFor(replicaSql, checkpoint(sourceSql), 15)).isZero();
            var target = new MigrationTarget("payment", "default", 0, SCHEMA, primary.getUrl(), "app",
                    source.password(), List.of(scripts), HISTORY, "acceptance", "v15", false, false, false, List.of(),
                    MigrationPhase.EXPAND, false, "", "", false);
            String committed;
            try (var blockArchive = primary.getConnection(); var blockReplica = secondary.getConnection()) {
                holdMetadata(blockArchive, LIVE + "_archive");
                holdMetadata(blockReplica, LIVE);
                var worker = Executors.newSingleThreadExecutor();
                try {
                    var release = worker.submit(() -> new MigrationTargetExecutor().execute(target));
                    awaitPendingLock(sourceAdmin, LIVE + "_archive");
                    insert(primary, 1025, 128);
                    blockArchive.rollback();
                    release.get(20, TimeUnit.SECONDS);
                    committed = checkpoint(sourceSql);
                    awaitPendingLock(replicaAdmin, LIVE);
                    Awaitility.await().atMost(Duration.ofSeconds(8)).until(() -> Integer.valueOf(1)
                            .equals(replicaAdmin.queryForObject("SELECT GTID_SUBSET(?, RECEIVED_TRANSACTION_SET) "
                                    + "FROM performance_schema.replication_connection_status WHERE CHANNEL_NAME=''",
                                    Integer.class, committed)));
                    assertThat(waitFor(replicaSql, committed, 1)).isOne();
                    assertThat(appliedV15(sourceSql)).isOne();
                    assertThat(appliedV15(replicaSql)).isZero();
                    // Use the existing reader to avoid queuing a fresh read behind the replica's
                    // pending DDL.
                    try (var query = blockReplica.createStatement();
                            var rows = query.executeQuery("SELECT COUNT(*) FROM " + LIVE)) {
                        rows.next();
                        assertThat(rows.getLong(1)).isEqualTo(1024);
                    }
                } finally {
                    blockReplica.rollback();
                    blockArchive.rollback();
                    worker.shutdownNow();
                }
            }
            long resumed = System.nanoTime();
            assertThat(waitFor(replicaSql, committed, 15)).isZero();
            long catchUpMs = Duration.ofNanos(System.nanoTime() - resumed).toMillis();
            assertThat(appliedV15(replicaSql)).isOne();
            var original = statements(sourceSql);
            assertThat(original).hasSize(1152);
            assertThat(statements(replicaSql)).isEqualTo(original);
            String index = """
                    SELECT column_name FROM information_schema.statistics WHERE table_schema=DATABASE()
                    AND table_name='payment_channel_statement' AND index_name='idx_statement_due' ORDER BY seq_in_index
                    """;
            assertThat(replicaSql.queryForList(index, String.class)).containsExactly("reconciled", "review_required",
                    "next_attempt_at", "statement_id");
            System.out.printf("PAYMENT_DDL_REPLICA rows=%d catchUpAfterReaderReleaseMs=%d%n", original.size(),
                    catchUpMs);
        }
    }

    private void awaitPendingLock(JdbcTemplate sql, String table) {
        Awaitility.await().atMost(Duration.ofSeconds(8)).until(() -> sql.queryForObject(
                "SELECT COUNT(*) FROM performance_schema.metadata_locks WHERE OBJECT_SCHEMA=? AND OBJECT_NAME=? "
                        + "AND LOCK_STATUS='PENDING'",
                Integer.class, SCHEMA, table) > 0);
    }

    private int appliedV15(JdbcTemplate sql) {
        return sql.queryForObject("SELECT COUNT(*) FROM " + HISTORY + " WHERE version='15' AND success=1",
                Integer.class);
    }

    private DriverManagerDataSource app(LocalMySql db) {
        return new DriverManagerDataSource(db.url().replace("socketTimeout=10000", "socketTimeout=25000"), "app",
                db.password());
    }

    private JdbcTemplate admin(LocalMySql db) {
        return new JdbcTemplate(new DriverManagerDataSource(db.url(), "root", db.password()));
    }

    private String checkpoint(JdbcTemplate sql) {
        String result = sql.queryForObject("SELECT @@GLOBAL.gtid_executed", String.class);
        assertThat(result).isNotBlank();
        return result;
    }

    private int waitFor(JdbcTemplate sql, String checkpoint, int seconds) {
        return sql.queryForObject("SELECT WAIT_FOR_EXECUTED_GTID_SET(?, ?)", Integer.class, checkpoint, seconds);
    }

    private void holdMetadata(Connection db, String table) throws SQLException {
        db.setAutoCommit(false);
        try (var query = db.createStatement(); var rows = query.executeQuery("SELECT COUNT(*) FROM " + table)) {
            assertThat(rows.next()).isTrue();
        }
    }

    private void insert(DriverManagerDataSource data, int start, int count) throws SQLException {
        try (var db = data.getConnection(); var insert = db.prepareStatement("""
                INSERT INTO payment_channel_statement(statement_id, channel, channel_trade_no, payment_id, amount,
                    statement_type, occurred_at, reconciled, created_at)
                VALUES (?, 'drill', ?, ?, ?, 'PAYMENT', CURRENT_TIMESTAMP(6), FALSE, CURRENT_TIMESTAMP(6))
                """)) {
            db.setAutoCommit(false);
            for (int id = start; id < start + count; id++) {
                insert.setLong(1, id);
                insert.setString(2, "payment-" + id);
                insert.setLong(3, id + 5000);
                insert.setBigDecimal(4, BigDecimal.valueOf(id, 2));
                insert.addBatch();
            }
            insert.executeBatch();
            db.commit();
        }
    }

    private List<Row> statements(JdbcTemplate sql) {
        return sql.query("""
                SELECT statement_id, payment_id, channel_trade_no, amount, reconciled, reconcile_attempt,
                    review_required, next_attempt_at FROM payment_channel_statement ORDER BY statement_id
                """, (rs, n) -> new Row(rs.getLong(1), rs.getLong(2), rs.getString(3), rs.getBigDecimal(4),
                rs.getBoolean(5), rs.getLong(6), rs.getBoolean(7), rs.getTimestamp(8).toInstant()));
    }

    private record Row(long id, long payment, String trade, BigDecimal amount, boolean reconciled, long attempts,
            boolean review, java.time.Instant next) {
    }
}
