package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.id.WorkerWindowAuthority.Window;
import com.emall.testsupport.LocalMySql;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

@EnabledIfSystemProperty(named = "emall.mysql.home", matches = ".+")
class DirectoryReplicaPromotionIT {
    private static final String FIRST = "1".repeat(64);
    private static final String LATE = "2".repeat(64);
    private static final String MOBILE = "3".repeat(64);

    @Test
    void aLaggingOrFencedServerCannotAnswerAuthorityReadsAndPromotionPreservesCommittedOwners(@TempDir Path work)
            throws Exception {
        Path home = Path.of(System.getProperty("emall.mysql.home"));
        try (var source = new LocalMySql(home, Files.createDirectory(work.resolve("source")), "emall_contract", "app");
                var candidate =
                        new LocalMySql(home, Files.createDirectory(work.resolve("replica")), "emall_contract", "app")) {
            source.start(31);
            candidate.start(32);
            var writer = new DirectoryMySqlNode(source);
            var replica = new DirectoryMySqlNode(candidate);
            assertThat(writer.string("SELECT @@server_uuid")).isNotEqualTo(replica.string("SELECT @@server_uuid"));
            candidate.follow(source);
            Flyway.configure().dataSource(writer.app).locations("classpath:db/migration").load().migrate();
            var first = writer.tx.execute(s -> writer.routes.bind("order-id", FIRST, 37, null, true));
            replica.awaitExecuted(writer.string("SELECT @@GLOBAL.gtid_executed"));
            assertThat(replica.rows("order-id", FIRST)).isOne();
            replica.admin.execute("STOP REPLICA SQL_THREAD");
            var late = writer.tx.execute(s -> writer.routes.bind("payment-id", LATE, 41, null, true));
            writer.tx.executeWithoutResult(s -> {
                writer.routes.bind("user-mobile", MOBILE, 43, null, true);
                assertThat(writer.routes.releaseErasedMobile(MOBILE, 43)).isTrue();
                long now = System.currentTimeMillis();
                writer.routes.reserveWorkerWindow(new Window(77, UUID.randomUUID(), now, now + 300_000));
            });
            writer.admin.execute("SET GLOBAL super_read_only=ON");
            String finalSource = writer.string("SELECT @@GLOBAL.gtid_executed");
            assertThat(replica.rows("payment-id", LATE)).isZero();
            assertThat(replica.admin.queryForObject("SELECT GTID_SUBSET(?, @@GLOBAL.gtid_executed)", Integer.class,
                    finalSource)).isZero();
            assertRefusesAuthority(replica);
            assertRefusesAuthority(writer);
            String watermark = "SELECT end_ms FROM snowflake_worker_window WHERE worker_id=77";
            assertThat(replica.string(watermark)).isEqualTo("0");
            replica.admin.execute("START REPLICA SQL_THREAD");
            replica.awaitExecuted(finalSource);
            assertThat(replica.string(watermark)).isEqualTo(writer.string(watermark)).isNotEqualTo("0");
            assertThat(replica.rows("payment-id", LATE)).isOne();
            assertRefusesAuthority(replica);
            replica.admin.execute("STOP REPLICA");
            assertThat(writer.string("SELECT @@GLOBAL.super_read_only")).isEqualTo("1");
            replica.admin.execute("SET GLOBAL read_only=OFF");
            long now = System.currentTimeMillis();
            var conflict = new Window(77, UUID.randomUUID(), now, now + 60_000);
            assertThatThrownBy(() -> replica.tx.executeWithoutResult(s -> replica.routes.reserveWorkerWindow(conflict)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            err -> assertThat(err.errorCode()).isEqualTo(ErrorCode.CONFLICT));
            replica.tx.executeWithoutResult(s -> {
                assertThat(replica.routes.resolve("order-id", FIRST)).contains(first);
                assertThat(replica.routes.resolve("payment-id", LATE)).contains(late);
                assertThat(replica.routes.scan(null, 10).routes()).containsExactlyInAnyOrder(first, late);
            });
            assertThatThrownBy(
                    () -> replica.tx.execute(s -> replica.routes.bind("user-mobile", MOBILE, 43, null, true)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            err -> assertThat(err.errorCode()).isEqualTo(ErrorCode.CONFLICT));
            var replacement = replica.tx.execute(s -> replica.routes.bind("user-mobile", MOBILE, 45, null, true));
            assertThat(replacement.shardKey()).isEqualTo(45);
            assertRefusesAuthority(writer);
        }
    }

    @ParameterizedTest(name = "source process lost, final payment in relay = {0}")
    @ValueSource(booleans = {false, true})
    void abruptSourceLossCannotTurnReceivedOrMissingGtidsIntoAuthority(boolean received, @TempDir Path work)
            throws Exception {
        Path home = Path.of(System.getProperty("emall.mysql.home"));
        try (var source = new LocalMySql(home, Files.createDirectory(work.resolve("source")), "emall_contract", "app");
                var candidate =
                        new LocalMySql(home, Files.createDirectory(work.resolve("replica")), "emall_contract", "app")) {
            source.start(31);
            candidate.start(32);
            var writer = new DirectoryMySqlNode(source);
            var replica = new DirectoryMySqlNode(candidate);
            String candidateId = replica.string("SELECT @@server_uuid");
            String sourceId = writer.string("SELECT @@server_uuid");
            assertThat(candidateId).isNotEqualTo(sourceId);
            candidate.follow(source);
            Flyway.configure().dataSource(writer.app).locations("classpath:db/migration").load().migrate();
            var first = writer.tx.execute(s -> writer.routes.bind("order-id", FIRST, 37, null, true));
            String baseline = writer.string("SELECT @@GLOBAL.gtid_executed");
            replica.awaitExecuted(baseline);
            replica.admin.execute(received ? "STOP REPLICA SQL_THREAD" : "STOP REPLICA");
            var payment = writer.tx.execute(s -> writer.routes.bind("payment-id", LATE, 41, null, true));
            // Save the only writer's acknowledged boundary before the source disappears.
            String acknowledged = writer.string("SELECT @@GLOBAL.gtid_executed");
            String delta =
                    writer.admin.queryForObject("SELECT GTID_SUBTRACT(?, ?)", String.class, acknowledged, baseline);
            assertThat(delta).isNotBlank();
            if (received) {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                while (!inRelay(replica, delta) && System.nanoTime() < deadline) {
                    Thread.sleep(50);
                }
                assertThat(inRelay(replica, delta)).as("receiver persisted the final source transaction").isTrue();
            }
            source.crash();
            assertThatThrownBy(() -> writer.string("SELECT 1")).isInstanceOf(CannotGetJdbcConnectionException.class);
            if (received) {
                replica.admin.execute("STOP REPLICA IO_THREAD");
            }
            assertThat(replica.rows("payment-id", LATE)).isZero();
            assertThat(checkpoint(replica, sourceId, acknowledged)).isEqualTo("WRONG_CANDIDATE");
            assertThat(checkpoint(replica, candidateId, null)).isEqualTo("MISSING_EVIDENCE");
            assertThat(checkpoint(replica, candidateId, baseline)).isEqualTo("MATCHED_CHECKPOINT");
            assertThat(checkpoint(replica, candidateId, acknowledged)).isEqualTo("MISSING_TRANSACTIONS");
            assertRefusesAuthority(replica);
            replica.admin.execute("START REPLICA SQL_THREAD");
            if (!received) {
                assertThat(replica.admin.queryForObject("SELECT WAIT_FOR_EXECUTED_GTID_SET(?, 1)", Integer.class,
                        acknowledged)).isOne();
                assertThat(checkpoint(replica, candidateId, acknowledged)).isEqualTo("MISSING_TRANSACTIONS");
                assertRefusesAuthority(replica);
                return;
            }
            replica.awaitExecuted(acknowledged);
            replica.admin.execute("STOP REPLICA");
            assertThat(checkpoint(replica, candidateId, baseline)).isEqualTo("EXTRA_TRANSACTIONS");
            assertThat(checkpoint(replica, candidateId, acknowledged)).isEqualTo("MATCHED_CHECKPOINT");
            assertThat(replica.rows("payment-id", LATE)).isOne();
            assertRefusesAuthority(replica);
            replica.admin.execute("SET GLOBAL read_only=OFF");
            assertThat(checkpoint(replica, candidateId, acknowledged)).isEqualTo("NOT_FENCED_FOR_INSPECTION");
            replica.tx.executeWithoutResult(s -> {
                assertThat(replica.routes.resolve("order-id", FIRST)).contains(first);
                assertThat(replica.routes.resolve("payment-id", LATE)).contains(payment);
            });
            assertThatThrownBy(() -> replica.tx.execute(s -> replica.routes.bind("payment-id", LATE, 999, null, true)))
                    .isInstanceOfSatisfying(BusinessException.class,
                            e -> assertThat(e.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        }
    }

    private boolean inRelay(DirectoryMySqlNode replica, String delta) {
        return Integer.valueOf(1).equals(replica.admin.queryForObject("""
                SELECT GTID_SUBSET(?, RECEIVED_TRANSACTION_SET)
                FROM performance_schema.replication_connection_status WHERE CHANNEL_NAME=''
                """, Integer.class, delta));
    }

    private String checkpoint(DirectoryMySqlNode node, String id, String gtids) throws Exception {
        Path sql = Path.of("ops/mysql/check-directory-checkpoint.sql");
        if (!Files.exists(sql)) {
            sql = Path.of("..").resolve(sql);
        }
        try (var connection = node.app.getConnection();
                var inputs = connection.prepareStatement("SET @candidate_uuid=?, @source_gtids=?");
                var query = connection.createStatement()) {
            inputs.setString(1, id);
            inputs.setString(2, gtids);
            inputs.execute();
            try (var row = query.executeQuery(Files.readString(sql))) {
                assertThat(row.next()).isTrue();
                return row.getString("checkpoint_result");
            }
        }
    }

    private void assertRefusesAuthority(DirectoryMySqlNode node) {
        unavailable(() -> node.tx.execute(s -> node.routes.resolve("order-id", FIRST)));
        unavailable(() -> node.tx.execute(s -> node.routes.resolve("payment-id", LATE)));
        unavailable(() -> node.tx.execute(s -> node.routes.scan(null, 10)));
        unavailable(() -> node.tx.execute(s -> node.routes.scan("z", 1)));
        unavailable(() -> node.tx.execute(s -> node.routes.bind("order-id", FIRST, 999, null, true)));
    }

    private void unavailable(Runnable read) {
        assertThatThrownBy(read::run).isInstanceOfSatisfying(BusinessException.class,
                err -> assertThat(err.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
    }
}
