package com.emall.routing;

import static com.emall.routing.SharedShardCopy.Action.BASELINE;
import static com.emall.routing.SharedShardCopy.Action.DISCARD;
import static com.emall.routing.SharedShardCopy.Action.PREPARE;
import static com.emall.routing.SharedShardCopy.Action.REPLAY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.baomidou.mybatisplus.extension.plugins.inner.DynamicTableNameInnerInterceptor;
import com.emall.common.archive.ArchiveAutoConfiguration;
import com.emall.common.archive.ArchiveRequest;
import com.emall.common.archive.ArchiveService;
import com.emall.common.event.EventContractException;
import com.emall.common.event.EventTypes;
import com.emall.common.event.OrderEventPayload;
import com.emall.common.event.OutboxEvent;
import com.emall.common.event.PaymentEventPayload;
import com.emall.common.messaging.AggregateVersionRecordMapper;
import com.emall.common.messaging.ConsumerExecutionResult;
import com.emall.common.messaging.MessageConsumerTemplate;
import com.emall.common.messaging.MybatisPlusAggregateVersionGuard;
import com.emall.common.messaging.MybatisPlusProcessedMessageRepositorySupport;
import com.emall.common.messaging.ProcessedMessageRecordMapper;
import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.mybatis.MybatisPlusAutoConfiguration;
import com.emall.common.outbox.MybatisPlusOutboxRepositorySupport;
import com.emall.common.outbox.OutboxEventMapper;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import com.emall.common.sharding.ShardRoutingDecision;
import com.emall.common.sharding.ShardMigrationState;
import com.emall.common.sharding.ShardRoutingProperties.KeyHash;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import com.emall.testsupport.KafkaContractBroker;
import com.emall.testsupport.MySqlContractDatabase;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.Path;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

class SharedShardBusinessSchemaMySqlIT {
    @TempDir
    static Path left;
    @TempDir
    static Path right;
    @RegisterExtension
    static final MySqlContractDatabase SOURCE = new MySqlContractDatabase(() -> left, false);
    @RegisterExtension
    static final MySqlContractDatabase TARGET = new MySqlContractDatabase(() -> right, false);

    @Test
    void upgradesHistoricalConsumerStateWithoutInferringOwners() {
        var data = SOURCE.dataSource();
        var admin = new JdbcTemplate(new DriverManagerDataSource(data.getUrl(), "root", data.getPassword()));
        for (String service : List.of("order", "inventory")) {
            String schema = "historical_" + service;
            admin.execute("CREATE DATABASE " + schema);
            String url = "jdbc:mysql://127.0.0.1:" + URI.create(data.getUrl().substring(5)).getPort() + "/" + schema;
            var db = new DriverManagerDataSource(url, "root", data.getPassword());
            var scripts =
                    Path.of("..", service, "src", "main", "resources", "db", "migration").toAbsolutePath().normalize();
            String location = "filesystem:" + scripts;
            Flyway.configure().dataSource(db).locations(location).target(service.equals("order") ? "19" : "13").load()
                    .migrate();
            var jdbc = new JdbcTemplate(db);
            jdbc.update("INSERT INTO processed_message(message_id,processed_at) VALUES('old',NOW(6))");
            jdbc.update("""
                    INSERT INTO consumed_aggregate_version(consumer_aggregate_id,consumer_name,aggregate_type,
                        aggregate_id,aggregate_version,event_id,updated_at)
                    VALUES('legacy:Order:99','legacy','Order','99',7,'old',NOW(6))
                    """);
            var upgrade = Flyway.configure().dataSource(db).locations(location).load();
            assertThat(upgrade.migrate().migrationsExecuted).isPositive();
            assertThat(upgrade.migrate().migrationsExecuted).isZero();
            assertThat(jdbc.queryForList("SELECT message_id FROM processed_message WHERE shard_owner IS NULL",
                    String.class)).containsExactly("old");
            assertThat(jdbc.queryForList("SELECT aggregate_version FROM consumed_aggregate_version"
                    + " WHERE event_id='old' AND shard_owner IS NULL", Long.class)).containsExactly(7L);
        }
    }

    @Test
    void preservesConsumerDecisionsAfterBaselineReplayAndRestore() throws Exception {
        var move = new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var source = consumer(move.source);
        var first = payment("paid-5", 5);
        var next = payment("paid-6", 6);
        var effects = new java.util.ArrayList<String>();
        java.util.function.Consumer<OutboxEvent> handler = event -> effects.add(event.eventId());
        String type = EventTypes.PAYMENT_SUCCEEDED;
        assertThat(source.consumeOwned(first, type, 11, handler)).isEqualTo(ConsumerExecutionResult.PROCESSED);
        move.source.update("""
                INSERT INTO processed_message(message_id,processed_at,shard_owner)
                VALUES('neighbor',UTC_TIMESTAMP(6),10)
                """);
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(2);
        assertThat(move.target.queryForList("SELECT message_id FROM processed_message", String.class))
                .containsExactly("paid-5");
        assertThatThrownBy(
                () -> move.source.update("UPDATE processed_message SET shard_owner=10 WHERE message_id='paid-5'"))
                .hasMessageContaining("Cannot change shard owner");
        assertThatThrownBy(() -> source.consumeOwned(first, type, 10, handler))
                .isInstanceOf(EventContractException.class);
        assertThatThrownBy(() -> source.consumeOwned(next, type, 10, handler))
                .isInstanceOf(EventContractException.class);
        assertThat(source.consumeOwned(next, type, 11, handler)).isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(move.copy(REPLAY).owners()).isOne();
        move.freeze();
        assertThatThrownBy(() -> move.source.update("DELETE FROM consumed_aggregate_version"))
                .hasMessageContaining("fenced");
        assertThatThrownBy(() -> move.target.update("DELETE FROM processed_message")).hasMessageContaining("fenced");
        assertThat(move.source.update("DELETE FROM processed_message WHERE message_id='neighbor'")).isOne();

        // Restore into a separate schema. Never grant the frozen destination a business
        // write permit.
        var target = (DriverManagerDataSource) move.target.getDataSource();
        move.target.execute("CREATE DATABASE restored_inbox");
        for (String table : List.of("processed_message", "consumed_aggregate_version")) {
            move.target.execute("CREATE TABLE restored_inbox." + table + " LIKE " + table);
            move.target.execute("INSERT INTO restored_inbox." + table + " SELECT * FROM " + table);
        }
        String url = target.getUrl().substring(0, target.getUrl().lastIndexOf('/') + 1) + "restored_inbox";
        var restored = consumer(
                new JdbcTemplate(new DriverManagerDataSource(url, target.getUsername(), target.getPassword())));
        assertThat(restored.consumeOwned(first, type, 11, handler)).isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThat(restored.consumeOwned(next, type, 11, handler)).isEqualTo(ConsumerExecutionResult.DUPLICATED);
        assertThat(restored.consumeOwned(payment("old", 5), type, 11, handler))
                .isEqualTo(ConsumerExecutionResult.STALE);
        assertThatThrownBy(() -> restored.consumeOwned(payment("wrong", 6), type, 10, handler))
                .isInstanceOf(EventContractException.class);
        assertThat(restored.consumeOwned(payment("paid-7", 7), type, 11, handler))
                .isEqualTo(ConsumerExecutionResult.PROCESSED);
        assertThat(effects).containsExactly("paid-5", "paid-6", "paid-7");
        assertThat(move.copy(DISCARD).rows()).isEqualTo(3);
        assertThat(move.target.queryForList("SELECT message_id FROM processed_message")).isEmpty();
        assertThat(move.target.queryForList("SELECT aggregate_version FROM consumed_aggregate_version")).isEmpty();
    }

    private static OutboxEvent payment(String id, long version) {
        var payload = new PaymentEventPayload(80001L, 90001L, 11L, BigDecimal.TEN, "SUCCEEDED", "CNY", "trade-1");
        return OutboxEvent.create(id, "Payment", "80001", EventTypes.PAYMENT_SUCCEEDED, "payment", "1.0.0", payload)
                .withAggregateVersion(version);
    }

    private static MessageConsumerTemplate consumer(JdbcTemplate jdbc) throws Exception {
        return consumer(jdbc, "order");
    }

    private static MessageConsumerTemplate consumer(JdbcTemplate jdbc, String service) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(ProcessedMessageRecordMapper.class);
        config.addMapper(AggregateVersionRecordMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        var inbox = new MybatisPlusProcessedMessageRepositorySupport(
                session.getMapper(ProcessedMessageRecordMapper.class)) {
        };
        var versions = new MybatisPlusAggregateVersionGuard(session.getMapper(AggregateVersionRecordMapper.class));
        return new MessageConsumerTemplate(new ObjectMapper().findAndRegisterModules(), inbox, BusinessMetrics.noop(),
                3, service, new DataSourceTransactionManager(jdbc.getDataSource()), versions);
    }

    @Test
    void handsOffArchiveWorkWithoutMovingPhysicalProgressOrDeletingActiveReservations() throws Exception {
        var move = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        var oldWorker = archive(move.source);
        var newWorker = archive(move.target);
        var request = archiveRequest(1);
        seedReservations(move.source);
        assertThat(oldWorker.archiveBatch(request).deletedRows()).isOne();
        move.activate();
        assertThatThrownBy(() -> oldWorker.archiveBatch(request)).hasMessageContaining("fenced");
        assertThat(progress(move.source)).isOne();
        assertThat(move.target.queryForList("SELECT * FROM archive_checkpoint")).isEmpty();
        assertThat(newWorker.archiveBatch(request).deletedRows()).isOne();
        assertThat(archive(move.target).archiveBatch(request).completedBatch()).isTrue();
        assertThat(progress(move.target)).isOne();
        assertThat(move.target.queryForList("SELECT request_id FROM inventory_reservation_archive", String.class))
                .containsExactlyInAnyOrder("a", "b");
        assertThat(move.source.queryForList("SELECT request_id FROM inventory_reservation_archive", String.class))
                .containsExactly("a");
        assertThat(move.target.queryForList("SELECT request_id FROM inventory_reservation", String.class))
                .containsExactlyInAnyOrder("active", "recent", "other-bucket");
        assertThat(
                move.source.queryForList("SELECT request_id FROM inventory_reservation WHERE sku_id=10", String.class))
                .containsExactly("neighbor");
        var stale = new ArchiveRequest("inventory_reservation", "inventory_reservation_archive", 3,
                request.cutoffDate().minusDays(1), 1);
        assertThatThrownBy(() -> newWorker.archiveBatch(stale)).hasMessageContaining("newer archive checkpoint");
        assertThat(progress(move.target)).isOne();
    }

    @Test
    void isolatesArchiveCheckpointsForPhysicalTablesOnTheSameDatabase() throws Exception {
        var move = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        var db = move.source;
        var worker = archive(db);
        var request = archiveRequest(1);
        seedReservations(db);
        for (String suffix : List.of("01", "02")) {
            String table = "inventory_reservation_" + suffix;
            db.execute("CREATE TABLE " + table + " LIKE inventory_reservation");
            db.update("INSERT INTO " + table + " SELECT * FROM inventory_reservation WHERE request_id='a'");
            db.update("UPDATE " + table + " SET request_id=?", "copy-" + suffix);
            var decision = new ShardRoutingDecision(request.sourceTable(), 11, 3, "cell-a", "inventory", 0,
                    Map.of(request.sourceTable(), table));
            try (var ignored = ShardContext.use(decision)) {
                assertThat(worker.archiveBatch(request).deletedRows()).isOne();
                assertThat(worker.archiveBatch(request).completedBatch()).isTrue();
            }
            assertThat(db.queryForList("SELECT * FROM " + table)).isEmpty();
        }
        assertThat(db.queryForList("SELECT * FROM inventory_reservation")).hasSize(6);
        assertThat(db.queryForList("SELECT table_name FROM archive_checkpoint WHERE copied_rows=1 AND deleted_rows=1",
                String.class)).containsExactlyInAnyOrder("inventory_reservation_01", "inventory_reservation_02");
        assertThat(db.queryForList("SELECT request_id FROM inventory_reservation_archive", String.class))
                .containsExactlyInAnyOrder("copy-01", "copy-02");
    }

    @Test
    void concurrentArchiveWorkersPreserveExactStatementIdsAndCommitEachBatchOnce() throws Exception {
        var move = new Move("payment", "payment_order", "payment_channel_statement", "payment_reconciliation_record",
                "payment_ledger_entry");
        var db = move.source;
        db.update("""
                INSERT INTO payment_channel_statement(statement_id,channel,channel_trade_no,payment_id,amount,
                    statement_type,occurred_at,reconciled,created_at,shard_id,biz_date) VALUES
                (9007199254740992,'test','a',11,1,'PAYMENT',NOW(6),TRUE,NOW(6),3,'2026-01-01'),
                (9007199254740993,'test','b',11,1,'PAYMENT',NOW(6),TRUE,NOW(6),3,'2026-01-01'),
                (9007199254740994,'test','c',11,1,'PAYMENT',NOW(6),TRUE,NOW(6),3,'2026-01-01'),
                (9007199254740995,'test','d',11,1,'PAYMENT',NOW(6),FALSE,NOW(6),3,'2025-01-01')
                """);
        var request = new ArchiveRequest("payment_channel_statement", "payment_channel_statement_archive", 3,
                LocalDate.of(2026, 2, 1), 1);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var start = new CyclicBarrier(2);
            var first = archive(db);
            var second = archive(db);
            var a = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return first.archiveBatch(request);
            });
            var b = workers.submit(() -> {
                start.await(10, TimeUnit.SECONDS);
                return second.archiveBatch(request);
            });
            assertThat(a.get(30, TimeUnit.SECONDS).deletedRows()).isOne();
            assertThat(b.get(30, TimeUnit.SECONDS).deletedRows()).isOne();
        } finally {
            workers.shutdownNow();
            assertThat(workers.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(db.queryForList("SELECT statement_id FROM payment_channel_statement_archive", Long.class))
                .containsExactlyInAnyOrder(9007199254740992L, 9007199254740993L);
        assertThat(db.queryForList("SELECT statement_id FROM payment_channel_statement", Long.class))
                .containsExactlyInAnyOrder(9007199254740994L, 9007199254740995L);
        assertThat(db.queryForObject("SELECT copied_rows FROM archive_checkpoint WHERE copied_rows=deleted_rows",
                Long.class)).isEqualTo(2L);
        assertThat(archive(db).archiveBatch(request).deletedRows()).isOne();
        assertThat(archive(db).archiveBatch(request).completedBatch()).isTrue();
        assertThat(db.queryForObject("SELECT statement_id FROM payment_channel_statement", Long.class))
                .isEqualTo(9007199254740995L);
    }

    @Test
    void rollsBackArchiveConflictsAndByteChangesBeforeAnotherWorkerRetries() throws Exception {
        var move = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        var db = move.source;
        var worker = archive(db);
        var request = archiveRequest(2);
        seedReservations(db);
        db.update("INSERT INTO inventory_reservation_archive SELECT * FROM inventory_reservation WHERE request_id='b'");
        db.update("UPDATE inventory_reservation_archive SET reason='conflict'");
        assertThatThrownBy(() -> worker.archiveBatch(request)).hasMessageContaining("Duplicate entry");
        assertThat(db.queryForList("SELECT * FROM archive_checkpoint")).isEmpty();
        assertThat(db.queryForList("SELECT reason FROM inventory_reservation_archive", String.class))
                .containsExactly("conflict");
        db.update("DELETE FROM inventory_reservation_archive");
        db.execute("""
                CREATE TRIGGER alter_archive BEFORE INSERT ON inventory_reservation_archive
                FOR EACH ROW SET NEW.reason=UPPER(NEW.reason)
                """);
        assertThatThrownBy(() -> worker.archiveBatch(request)).hasMessageContaining("does not match locked rows");
        assertThat(db.queryForList("SELECT * FROM archive_checkpoint")).isEmpty();
        assertThat(db.queryForList("SELECT * FROM inventory_reservation_archive")).isEmpty();
        assertThat(db.queryForList("SELECT * FROM inventory_reservation")).hasSize(6);
        db.execute("DROP TRIGGER alter_archive");
        assertThat(archive(db).archiveBatch(request).copiedRows()).isEqualTo(2);
        assertThat(progress(db)).isEqualTo(2);
        assertThat(db.queryForList("SELECT request_id FROM inventory_reservation_archive", String.class))
                .containsExactlyInAnyOrder("a", "b");
    }

    private static void seedReservations(JdbcTemplate db) {
        db.update("""
                INSERT INTO inventory_reservation(request_id,sku_id,quantity,status,reason,expires_at,
                    created_at,updated_at,shard_id,biz_date) VALUES
                ('a',11,1,'RELEASED','ok',NOW(6),NOW(6),NOW(6),3,'2026-01-01'),
                ('b',11,1,'RELEASED','ok',NOW(6),NOW(6),NOW(6),3,'2026-01-01'),
                ('active',11,1,'RESERVED','hold',NOW(6),NOW(6),NOW(6),3,'2025-01-01'),
                ('recent',11,1,'RELEASED','ok',NOW(6),NOW(6),NOW(6),3,'2026-02-01'),
                ('other-bucket',11,1,'RELEASED','ok',NOW(6),NOW(6),NOW(6),4,'2025-01-01'),
                ('neighbor',10,1,'RELEASED','ok',NOW(6),NOW(6),NOW(6),3,'2026-01-01')
                """);
    }

    private static long progress(JdbcTemplate db) {
        return db.queryForObject("""
                SELECT copied_rows FROM archive_checkpoint WHERE copied_rows=deleted_rows
                   AND table_name='inventory_reservation' AND shard_id=3
                """, Long.class);
    }

    private static ArchiveRequest archiveRequest(int limit) {
        return new ArchiveRequest("inventory_reservation", "inventory_reservation_archive", 3, LocalDate.of(2026, 2, 1),
                limit);
    }

    private static ArchiveService archive(JdbcTemplate db) throws Exception {
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db.getDataSource());
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("tableRouter",
                new ShardRoutingAutoConfiguration().shardDynamicTableNameInnerInterceptor());
        factory.setPlugins(new MybatisPlusAutoConfiguration().mybatisPlusInterceptor(false,
                beans.getBeanProvider(DynamicTableNameInnerInterceptor.class)));
        var session = new SqlSessionTemplate(factory.getObject());
        var config = new ArchiveAutoConfiguration();
        return config.archiveService(config.archiveRepository(session));
    }

    @Test
    void transfersStockLedgerSplitReservationSequenceAndRequestWithoutTouchingSeededStock() throws Exception {
        var move = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        var from = move.source;
        var to = move.target;
        // A physical checkpoint can cover owners outside the moving slice, even with
        // matching table and shard IDs.
        String checkpoint = """
                INSERT INTO archive_checkpoint(checkpoint_id,table_name,shard_id,cutoff_date,last_archived_at,
                    copied_rows,deleted_rows) VALUES(1,'inventory_reservation',3,?,UTC_TIMESTAMP(6),?,?)
                """;
        from.update(checkpoint, "2026-02-01", 40, 40);
        to.update(checkpoint, "2026-01-01", 9, 9);
        String progress = "SELECT * FROM archive_checkpoint ORDER BY checkpoint_id";
        var sourceProgress = from.queryForList(progress);
        var targetProgress = to.queryForList(progress);
        assertThat(targetProgress).hasSize(1).isNotEqualTo(sourceProgress);
        from.update("""
                INSERT INTO inventory_item(sku_id,total,reserved,sold,updated_at)
                VALUES(11,30,3,0,UTC_TIMESTAMP(6))
                """);
        from.update("""
                INSERT INTO inventory_stock_ledger(ledger_id,sku_id,request_id,operation,bucket_no,
                    total_delta,reserved_delta,sold_delta,created_at) VALUES
                ('r1',11,'hold:request','STOCK_RESERVED',1,0,1,0,UTC_TIMESTAMP(6)),
                ('r2',11,'hold:request','STOCK_RESERVED',2,0,2,0,UTC_TIMESTAMP(6))
                """);
        sequence(from, "InventoryReservation:hold:request");
        request(from, "reserve", "InventoryReservation", "11");
        event(from, "InventoryReservation", "hold:request", "skuId", 11);
        from.update("""
                INSERT INTO inventory_reservation_archive(request_id,sku_id,quantity,status,reason,expires_at,
                    created_at,updated_at) VALUES
                ('target',11,2,'RELEASED','',NOW(6),NOW(6),NOW(6)),
                ('neighbor',10,1,'RELEASED','',NOW(6),NOW(6),NOW(6))
                """);
        from.update("INSERT INTO idempotency_record_archive SELECT * FROM idempotency_record");
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(8);
        assertThat(to.queryForList(progress)).isEqualTo(targetProgress);
        assertThat(to.queryForList("SELECT request_id FROM inventory_reservation_archive", String.class))
                .containsExactly("target");
        assertThat(to.queryForObject("SELECT idempotency_key FROM idempotency_record_archive", String.class))
                .isEqualTo("reserve");
        from.update("INSERT INTO outbox_event_archive SELECT * FROM outbox_event");
        assertThat(
                to.queryForObject("SELECT SUM(reserved_delta) FROM inventory_stock_ledger WHERE sku_id=11", Long.class))
                .isEqualTo(3);
        assertThatThrownBy(() -> from.update("DELETE FROM inventory_stock_ledger WHERE ledger_id='r1'"))
                .hasMessageContaining("orphan");
        from.update("UPDATE outbox_aggregate_sequence SET aggregate_version=2");
        from.update("UPDATE outbox_event SET status='PUBLISHED'");
        from.update("UPDATE idempotency_record SET status='SUCCEEDED'");
        assertThat(move.copy(REPLAY).owners()).isOne();
        assertThat(to.queryForObject("SELECT status FROM idempotency_record", String.class)).isEqualTo("SUCCEEDED");
        assertThat(to.queryForObject("SELECT aggregate_version FROM outbox_aggregate_sequence", Integer.class))
                .isEqualTo(2);
        assertThat(to.queryForObject("SELECT status FROM outbox_event", String.class)).isEqualTo("PUBLISHED");
        assertThat(to.queryForObject("SELECT event_id FROM outbox_event_archive", String.class)).isEqualTo("first");
        assertThat(from.queryForList(progress)).isEqualTo(sourceProgress);
        assertThat(to.queryForList(progress)).isEqualTo(targetProgress);
        move.freeze();
        assertThatThrownBy(() -> from.update("DELETE FROM inventory_reservation_archive WHERE sku_id=11"))
                .hasMessageContaining("fenced");
        assertThat(from.update("DELETE FROM inventory_reservation_archive WHERE sku_id=10")).isOne();
        assertThatThrownBy(() -> from.update("UPDATE outbox_event SET retry_count=2")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> from.update("UPDATE outbox_aggregate_sequence SET aggregate_version=3"))
                .hasMessageContaining("fenced");
        assertThatThrownBy(() -> from.update("DELETE FROM idempotency_record")).hasMessageContaining("fenced");
        assertThat(move.copy(DISCARD).rows()).isEqualTo(9);
        assertThat(from.queryForList(progress)).isEqualTo(sourceProgress);
        assertThat(to.queryForList(progress)).isEqualTo(targetProgress);
        assertThat(to.queryForList("SELECT sku_id FROM inventory_stock_ledger ORDER BY sku_id", Long.class))
                .containsExactly(10001L, 10002L);
    }

    @Test
    void assignsRefundCallbackAndEventVersionByOrderUsingExactPaymentIds() throws Exception {
        var move = new Move("payment", "payment_order", "payment_channel_statement", "payment_reconciliation_record",
                "payment_ledger_entry");
        var from = move.source;
        var to = move.target;
        from.update("""
                INSERT INTO payment_order(payment_id,request_id,order_id,user_id,amount,channel,status,
                    order_confirmed,created_at,updated_at)
                VALUES(9007199254740993,'r',11,22,12.50,'test','PAID',1,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        from.update("""
                INSERT INTO payment_route_index VALUES
                (9007199254740993,'r',11,22,UTC_TIMESTAMP(6)),(9007199254740992,'n',10,23,UTC_TIMESTAMP(6))
                """);
        from.update("""
                INSERT INTO payment_refund_order(refund_id,payment_id,request_id,channel,amount,status,reason,
                    created_at,updated_at) VALUES
                (1,9007199254740993,'refund','test',12.50,'PROCESSING','test',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        request(from, "create", "Payment", "11");
        request(from, "callback", "PaymentCallback", "9007199254740993");
        request(from, "refund", "PaymentRefund", "9007199254740993");
        request(from, "neighbor", "PaymentCallback", "9007199254740992");
        sequence(from, "Payment:9007199254740993");
        sequence(from, "Payment:9007199254740992");
        event(from, "Payment", "9007199254740993", "orderId", 11);
        from.update("INSERT INTO payment_route_index VALUES(70001,'historical',11,22,NOW(6))");
        from.update("""
                INSERT INTO payment_order_archive(payment_id,request_id,order_id,user_id,amount,channel,status,
                    order_confirmed,created_at,updated_at)
                VALUES(70001,'historical',11,22,12.50,'test','PAID',1,NOW(6),NOW(6))
                """);
        from.update("""
                INSERT INTO payment_ledger_entry_archive(ledger_id,payment_id,order_id,user_id,direction,amount,
                    currency,business_type,reference_id,created_at)
                VALUES(1,70001,11,22,'CREDIT',12.50,'CNY','Payment','historical',NOW(6))
                """);
        from.update("""
                INSERT INTO payment_channel_statement_archive(statement_id,channel,channel_trade_no,payment_id,
                    amount,statement_type,occurred_at,reconciled,created_at)
                VALUES(1,'test','old',70001,12.50,'PAY',NOW(6),1,NOW(6))
                """);
        from.update("""
                INSERT INTO payment_reconciliation_record_archive(record_id,statement_id,payment_id,channel_trade_no,
                    statement_type,status,message,created_at)
                VALUES(1,1,70001,'old','PAY','MATCHED','old',NOW(6))
                """);
        from.update("INSERT INTO outbox_event_archive SELECT * FROM outbox_event");
        from.update("INSERT INTO idempotency_record_archive SELECT * FROM idempotency_record"
                + " WHERE idempotency_key IN ('callback','neighbor')");
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(15);
        assertThat(to.queryForList("SELECT idempotency_key FROM idempotency_record_archive", String.class))
                .containsExactly("callback");
        for (String table : List.of("payment_order_archive", "payment_ledger_entry_archive",
                "payment_channel_statement_archive", "payment_reconciliation_record_archive")) {
            assertThat(to.queryForList("SELECT payment_id FROM " + table, Long.class)).containsExactly(70001L);
        }
        assertThatThrownBy(() -> from.update("DELETE FROM payment_route_index WHERE payment_id=70001"))
                .hasMessageContaining("orphan");
        assertThatThrownBy(() -> from.update("UPDATE payment_channel_statement_archive SET payment_id=70002"))
                .hasMessageContaining("owner");
        from.update("UPDATE payment_reconciliation_record_archive SET message='verified'");
        assertThat(to.queryForList("SELECT idempotency_key FROM idempotency_record", String.class))
                .containsExactlyInAnyOrder("create", "callback", "refund");
        assertThat(to.queryForList("SELECT aggregate_key FROM outbox_aggregate_sequence", String.class))
                .containsExactly("Payment:9007199254740993");
        assertThatThrownBy(() -> from.update("DELETE FROM payment_route_index WHERE order_id=11"))
                .hasMessageContaining("orphan");
        assertThatThrownBy(() -> request(from, "invalid", "PaymentRefund", "09007199254740993"))
                .hasMessageContaining("owner");
        from.update("UPDATE payment_refund_order SET status='SUCCEEDED'");
        from.update("UPDATE idempotency_record SET status='SUCCEEDED' WHERE idempotency_key='refund'");
        assertThat(move.copy(REPLAY).owners()).isOne();
        assertThat(to.queryForObject("SELECT status FROM payment_refund_order", String.class)).isEqualTo("SUCCEEDED");
        assertThat(to.queryForObject("SELECT message FROM payment_reconciliation_record_archive", String.class))
                .isEqualTo("verified");
        move.freeze();
        assertThatThrownBy(() -> from.update("DELETE FROM payment_channel_statement_archive"))
                .hasMessageContaining("fenced");
        assertThatThrownBy(() -> from.update("DELETE FROM payment_refund_order")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> from.update("UPDATE outbox_event SET retry_count=1")).hasMessageContaining("fenced");
        assertThat(from.update("UPDATE idempotency_record SET status='SUCCEEDED' WHERE idempotency_key='neighbor'"))
                .isOne();
        assertThat(move.copy(DISCARD).rows()).isEqualTo(15);
    }

    @Test
    void capturesOrderPublicationAndPreservesTheNeighborRoute() throws Exception {
        var move = new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var from = move.source;
        var to = move.target;
        from.update("""
                INSERT INTO order_record(order_id,request_id,user_id,sku_id,quantity,unit_price,subtotal_amount,
                    discount_amount,payable_amount,currency,price_version,status,created_at,updated_at)
                VALUES(9007199254740993,'create',11,7,1,12.50,12.50,0,12.50,'CNY',1,'CREATED',
                       UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        from.update("""
                INSERT INTO order_route_index VALUES
                (9007199254740993,'create',11,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6)),
                (9007199254740992,'other',10,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        request(from, "create", "Order", "11");
        sequence(from, "Order:9007199254740993");
        sequence(from, "Order:9007199254740992");
        event(from, "Order", "9007199254740993", "userId", 11);
        from.update("INSERT INTO order_record_archive SELECT * FROM order_record");
        from.update("INSERT INTO outbox_event_archive SELECT * FROM outbox_event");
        from.update("INSERT INTO idempotency_record_archive SELECT * FROM idempotency_record");
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(8);
        assertThat(to.queryForObject("SELECT user_id FROM order_record_archive", Long.class)).isEqualTo(11);
        assertThat(to.queryForObject("SELECT event_id FROM outbox_event_archive", String.class)).isEqualTo("first");
        from.update("DELETE FROM outbox_event_archive");
        assertThat(to.queryForList("SELECT order_id FROM order_route_index", Long.class))
                .containsExactly(9007199254740993L);
        assertThat(to.queryForObject("SELECT publish_due_at IS NOT NULL FROM order_route_index", Boolean.class))
                .isTrue();
        from.update("UPDATE order_route_index SET publish_due_at=NULL WHERE user_id=11");
        assertThat(move.copy(REPLAY).owners()).isOne();
        assertThat(to.queryForObject("SELECT publish_due_at IS NULL FROM order_route_index", Boolean.class)).isTrue();
        assertThat(to.queryForList("SELECT event_id FROM outbox_event_archive")).isEmpty();
        move.freeze();
        assertThatThrownBy(() -> from.update("DELETE FROM idempotency_record_archive")).hasMessageContaining("fenced");
        assertThatThrownBy(() -> from.update("UPDATE order_route_index SET publish_due_at=NOW() WHERE user_id=11"))
                .hasMessageContaining("fenced");
        assertThat(from.update("UPDATE order_route_index SET publish_due_at=NULL WHERE user_id=10")).isOne();
        assertThat(move.copy(DISCARD).rows()).isEqualTo(7);
    }

    @Test
    void copiesProductSequenceEvenAfterPublicationRemovesTheEvent() throws Exception {
        var move = new Move("product", "product", "outbox_event");
        var from = move.source;
        from.update("""
                INSERT INTO product(sku_id,spu_id,title,category,price,status,created_at,updated_at)
                VALUES(11,3,'item','book',19.99,'ON_SALE',UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """);
        sequence(from, "Product:11");
        event(from, "Product", "11", "skuId", 11);
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(3);
        from.update("DELETE FROM outbox_event");
        from.update("UPDATE outbox_aggregate_sequence SET aggregate_version=2");
        assertThat(move.copy(REPLAY).rows()).isEqualTo(2);
        assertThat(move.target.queryForObject("SELECT aggregate_version FROM outbox_aggregate_sequence", Long.class))
                .isEqualTo(2);
        assertThat(move.target.queryForObject("SELECT COUNT(*) FROM outbox_event", Integer.class)).isZero();
        move.freeze();
        assertThatThrownBy(() -> sequence(from, "Product:19")).hasMessageContaining("fenced");
        assertThat(move.copy(DISCARD).rows()).isEqualTo(2);
        assertThat(move.target.queryForList("SELECT sku_id FROM product ORDER BY sku_id", Long.class))
                .containsExactly(10001L, 10002L);
    }

    @Test
    void frozenOutboxHeadsCannotStarveTheNextOwnerInTheSameTable() throws Exception {
        var move = new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var db = move.source;
        var now = Instant.now();
        for (int index = 1; index <= 6; index++) {
            db.update("""
                    INSERT INTO outbox_event(event_id,aggregate_type,aggregate_id,event_type,payload,status,retry_count,
                        next_retry_at,created_at,updated_at)
                    VALUES(?,'Order',?,'changed',JSON_OBJECT('userId',?),?,0,
                        UTC_TIMESTAMP(6) + INTERVAL ? HOUR,UTC_TIMESTAMP(6) + INTERVAL ? SECOND,UTC_TIMESTAMP(6))
                    """, "event-" + index, Integer.toString(index), index <= 4 ? 11 : 10,
                    index % 2 == 0 ? "FAILED" : "NEW", index % 2 == 0 ? 1 : -1, index);
        }
        move.prepare();
        assertThat(move.copy(BASELINE).rows()).isEqualTo(4);
        move.freeze();
        var repository = outbox(db);
        int resumed = 0;
        var dispatched = new java.util.ArrayList<String>();
        for (int batch = 0; batch < 10; batch++) {
            resumed += repository.rescheduleFailed(now, 1);
            var claimed = repository.claimPublishable("other", now, Duration.ofSeconds(30), 1);
            assertThat(claimed).hasSizeLessThanOrEqualTo(1);
            for (var event : claimed) {
                dispatched.add(event.eventId());
                assertThat(repository.finishClaim("other", event.published())).isTrue();
            }
        }
        assertThat(resumed).isOne();
        assertThat(dispatched).containsExactlyInAnyOrder("event-5", "event-6");
        assertThat(db.queryForList("SELECT status FROM outbox_event ORDER BY event_id", String.class))
                .containsExactly("NEW", "FAILED", "NEW", "FAILED", "PUBLISHED", "PUBLISHED");
        assertThat(move.copy(DISCARD).rows()).isEqualTo(4);
    }

    @Test
    void freezeRejectsLiveClaimsAndAllowsExpiredClaimsToMoveWithoutBlockingNeighbors() throws Exception {
        var move = new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var session = new java.util.Properties();
        session.setProperty("connectionTimeZone", "+08:00");
        session.setProperty("forceConnectionTimeZoneToSession", "true");
        ((DriverManagerDataSource) move.source.getDataSource()).setConnectionProperties(session);
        assertThat(move.source.queryForObject("SELECT @@session.time_zone", String.class)).isEqualTo("+08:00");
        var original = outbox(move.source);
        cancel(move.source, original, 101, 11);
        cancel(move.source, original, 102, 10);
        move.prepare();
        move.copy(BASELINE);
        var claims = original.claimPublishable("previous", Instant.now(), Duration.ofMinutes(5), 2);
        assertThat(claims).hasSize(2);
        assertThat(move.source.queryForObject("""
                SELECT TIMESTAMPDIFF(SECOND, CURRENT_TIMESTAMP(6), claimed_until)
                FROM outbox_event WHERE event_id='cancel-101'
                """, Long.class)).as("actual lease lifetime in MySQL").isBetween(240L, 300L);
        assertThat(original.claimPublishable("fast-clock", Instant.now().plus(Duration.ofDays(1)),
                Duration.ofMinutes(1), 2)).isEmpty();
        var moving = claims.stream().filter(e -> e.eventId().equals("cancel-101")).findFirst().orElseThrow();
        var neighbor = claims.stream().filter(e -> e.eventId().equals("cancel-102")).findFirst().orElseThrow();
        assertThatThrownBy(move::freeze).hasMessageContaining("outbox");
        assertThat(move.source.update("UPDATE outbox_event SET claimed_until=NULL WHERE event_id='cancel-101'"))
                .isOne();
        assertThatThrownBy(move::freeze).hasMessageContaining("outbox");
        move.source.update("""
                UPDATE outbox_event SET claimed_until=CURRENT_TIMESTAMP(6)-INTERVAL 1 MINUTE
                WHERE event_id='cancel-101'
                """);
        move.copy(REPLAY);
        move.freeze();
        assertThat(original.finishClaim("previous", moving.published())).isFalse();
        assertThat(original.finishClaim("previous", neighbor.published())).isTrue();
        move.promote();
        var replacement = outbox(move.target);
        var resumed = replacement.claimPublishable("next", Instant.now(), Duration.ofMinutes(1), 1);
        assertThat(resumed).extracting(OutboxEvent::eventId).containsExactly("cancel-101");
        assertThat(replacement.finishClaim("previous", moving.published())).isFalse();
        assertThat(replacement.finishClaim("next", resumed.get(0).published())).isTrue();
    }

    @Test
    @EnabledIf(KafkaContractBroker.CONDITION)
    void resumesTheGroupAfterDatabaseCommitAndMovesOnlyThePendingOwnersEvents() throws Exception {
        var orders =
                new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var inventory = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        inventory.source.update("""
                INSERT INTO inventory_item(sku_id,total,reserved,sold,updated_at)
                VALUES(11,30,3,0,UTC_TIMESTAMP(6)),(10,30,3,0,UTC_TIMESTAMP(6))
                """);
        var outgoing = outbox(orders.source);
        cancel(orders.source, outgoing, 100, 10);
        cancel(orders.source, outgoing, 101, 11);
        KafkaContractBroker.run(left.resolve("broker"), bootstrap -> {
            try (var kafka = new ShardHandoffKafka(bootstrap)) {
                var original = kafka.publisher(outgoing);
                assertThat(original.publishBatch(1)).isOne();
                assertThat(original.publishBatch(1)).isOne();
                try (var first = kafka.subscribe()) {
                    release(first, 0, 100, inventory.source, ConsumerExecutionResult.PROCESSED);
                    first.commitSync(Duration.ofSeconds(10));
                    release(first, 1, 101, inventory.source, ConsumerExecutionResult.PROCESSED);
                    // Lose the offset commit after the inventory transaction has committed.
                    ShardHandoffKafka.assertOffsets(first, 1, 2);
                }
                cancel(orders.source, outgoing, 102, 11);
                cancel(orders.source, outgoing, 103, 10);
                orders.activate();
                inventory.activate();
                assertThat(reserved(inventory.target, 11)).isEqualTo(2);
                assertThat(kafka.publisher(outbox(orders.target)).publishBatch(1)).isOne();
                assertThat(original.publishBatch(1)).isZero();
                assertThat(original.publishBatch(1)).isOne();
                try (var next = kafka.subscribe()) {
                    release(next, 1, 101, inventory.target, ConsumerExecutionResult.DUPLICATED);
                    assertThat(reserved(inventory.target, 11)).isEqualTo(2);
                    ShardHandoffKafka.assertOffsets(next, 1, 4);
                    next.commitSync(Duration.ofSeconds(10));
                    release(next, 2, 102, inventory.target, ConsumerExecutionResult.PROCESSED);
                    next.commitSync(Duration.ofSeconds(10));
                    release(next, 3, 103, inventory.source, ConsumerExecutionResult.PROCESSED);
                    next.commitSync(Duration.ofSeconds(10));
                    ShardHandoffKafka.assertOffsets(next, 4, 4);
                }
                assertThat(reserved(inventory.target, 11)).isOne();
                assertThat(reserved(inventory.source, 11)).isEqualTo(2);
                assertThat(reserved(inventory.source, 10)).isOne();
                assertThat(
                        orders.source.queryForList("SELECT status FROM outbox_event ORDER BY event_id", String.class))
                        .containsExactly("PUBLISHED", "PUBLISHED", "NEW", "PUBLISHED");
                assertThat(
                        orders.target.queryForList("SELECT status FROM outbox_event ORDER BY event_id", String.class))
                        .containsExactly("PUBLISHED", "PUBLISHED");
            }
        });
    }

    @Test
    @EnabledIf(KafkaContractBroker.CONDITION)
    void rebalancesTwoPartitionsWithoutSkippingAReceiptOrRewindingTheNeighbor() throws Exception {
        var orders =
                new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var inventory = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        inventory.source.update("""
                INSERT INTO inventory_item(sku_id,total,reserved,sold,updated_at)
                VALUES(11,30,4,0,UTC_TIMESTAMP(6)),(10,30,4,0,UTC_TIMESTAMP(6))
                """);
        var outgoing = outbox(orders.source);
        KafkaContractBroker.run(left.resolve("group-broker"), bootstrap -> {
            try (var kafka = new ShardHandoffKafka(bootstrap, 2); var survivor = kafka.subscribe()) {
                var original = kafka.publisher(outgoing);
                TopicPartition moving;
                TopicPartition neighbor;
                long replay;
                try (var departing = kafka.subscribe()) {
                    ShardHandoffKafka.split(departing, survivor);
                    moving = departing.assignment().iterator().next();
                    neighbor = survivor.assignment().iterator().next();
                    long prior = ShardHandoffKafka.orderFor(moving, 300);
                    long adjacent = ShardHandoffKafka.orderFor(neighbor, 400);
                    replay = ShardHandoffKafka.orderFor(moving, 500);
                    cancel(orders.source, outgoing, prior, 11);
                    assertThat(original.publishBatch(1)).isOne();
                    release(ShardHandoffKafka.next(departing, moving, 0, prior), prior, inventory.source,
                            ConsumerExecutionResult.PROCESSED);
                    departing.commitSync(Duration.ofSeconds(10));
                    cancel(orders.source, outgoing, adjacent, 10);
                    assertThat(original.publishBatch(1)).isOne();
                    release(ShardHandoffKafka.next(survivor, neighbor, 0, adjacent), adjacent, inventory.source,
                            ConsumerExecutionResult.PROCESSED);
                    survivor.commitSync(Duration.ofSeconds(10));
                    cancel(orders.source, outgoing, replay, 11);
                    assertThat(original.publishBatch(1)).isOne();
                    release(ShardHandoffKafka.next(departing, moving, 1, replay), replay, inventory.source,
                            ConsumerExecutionResult.PROCESSED);
                    ShardHandoffKafka.assertOffsets(departing, moving, 1, 2);
                    ShardHandoffKafka.assertOffsets(survivor, neighbor, 1, 1);
                    orders.activate();
                    inventory.activate();
                    // Leave after copying the database receipt but before acknowledging its Kafka
                    // offset.
                }
                release(ShardHandoffKafka.next(survivor, moving, 1, replay), replay, inventory.target,
                        ConsumerExecutionResult.DUPLICATED);
                assertThat(survivor.assignment()).containsExactlyInAnyOrder(moving, neighbor);
                assertThat(reserved(inventory.target, 11)).isEqualTo(2);
                survivor.commitSync(Duration.ofSeconds(10));
                ShardHandoffKafka.assertOffsets(survivor, moving, 2, 2);
                ShardHandoffKafka.assertOffsets(survivor, neighbor, 1, 1);

                var incoming = outbox(orders.target);
                long fresh = ShardHandoffKafka.orderFor(moving, 600);
                cancel(orders.target, incoming, fresh, 11);
                assertThat(kafka.publisher(incoming).publishBatch(1)).isOne();
                release(ShardHandoffKafka.next(survivor, moving, 2, fresh), fresh, inventory.target,
                        ConsumerExecutionResult.PROCESSED);
                survivor.commitSync(Duration.ofSeconds(10));
                long retained = ShardHandoffKafka.orderFor(neighbor, 700);
                cancel(orders.source, outgoing, retained, 10);
                assertThat(original.publishBatch(1)).isOne();
                release(ShardHandoffKafka.next(survivor, neighbor, 1, retained), retained, inventory.source,
                        ConsumerExecutionResult.PROCESSED);
                survivor.commitSync(Duration.ofSeconds(10));
                ShardHandoffKafka.assertOffsets(survivor, moving, 3, 3);
                ShardHandoffKafka.assertOffsets(survivor, neighbor, 2, 2);
                assertThat(reserved(inventory.target, 11)).isOne();
                assertThat(reserved(inventory.source, 11)).isEqualTo(2);
                assertThat(reserved(inventory.source, 10)).isEqualTo(2);
                assertThat(inventory.target.queryForList("SELECT shard_owner FROM processed_message", Long.class))
                        .containsExactly(11L, 11L, 11L);
            }
        });
    }

    private static void cancel(JdbcTemplate db, MybatisPlusOutboxRepositorySupport repository, long id, long owner) {
        var payload = new OrderEventPayload(id, owner, owner, 1, "WEB", "test", "web", BigDecimal.ONE, BigDecimal.ONE,
                BigDecimal.ZERO, BigDecimal.ONE, "CNY", 1, "", "reservation-" + id, "CANCELLED");
        new TransactionTemplate(new DataSourceTransactionManager(db.getDataSource())).executeWithoutResult(tx -> {
            db.update("INSERT INTO order_route_index VALUES(?,?,?,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))", id,
                    "create-" + id, owner);
            repository.save(OutboxEvent.create("cancel-" + id, "Order", Long.toString(id), EventTypes.ORDER_CANCELLED,
                    "order", "1.0.0", payload));
        });
    }

    private static void release(KafkaConsumer<String, String> group, long offset, long orderId, JdbcTemplate db,
            ConsumerExecutionResult expected) throws Exception {
        release(ShardHandoffKafka.next(group, offset, orderId), orderId, db, expected);
    }

    private static void release(String message, long orderId, JdbcTemplate db, ConsumerExecutionResult expected)
            throws Exception {
        var handler = consumer(db, "inventory");
        var event = handler.decode(message);
        assertThat(event.eventId()).isEqualTo("cancel-" + orderId);
        var payload = OrderEventPayload.from(event);
        assertThat(payload.orderId()).isEqualTo(orderId);
        assertThat(handler.consumeOwned(event, EventTypes.ORDER_CANCELLED, payload.skuId(),
                ignored -> assertThat(db.update(
                        "UPDATE inventory_item SET reserved=reserved-1 WHERE sku_id=? AND reserved>0", payload.skuId()))
                        .isOne()))
                .isEqualTo(expected);
    }

    private static int reserved(JdbcTemplate db, long sku) {
        return db.queryForObject("SELECT reserved FROM inventory_item WHERE sku_id=?", Integer.class, sku);
    }

    @Test
    @EnabledIf(KafkaContractBroker.CONDITION)
    void recoversAfterPublisherExitsBetweenBrokerAckAndDatabaseReceipt() throws Exception {
        var orders =
                new Move("order", "order_record", "order_create_saga", "order_payment_confirmation", "outbox_event");
        var inventory = new Move("inventory", "inventory_item", "inventory_bucket", "inventory_reservation");
        inventory.source.update("""
                INSERT INTO inventory_item(sku_id,total,reserved,sold,updated_at)
                VALUES(11,30,3,0,UTC_TIMESTAMP(6))
                """);
        cancel(orders.source, outbox(orders.source), 201, 11);
        orders.prepare();
        orders.copy(BASELINE);
        KafkaContractBroker.run(left.resolve("crash-broker"), bootstrap -> {
            try (var kafka = new ShardHandoffKafka(bootstrap); var group = kafka.subscribe()) {
                kafka.crashAfterAck(left, (DriverManagerDataSource) orders.source.getDataSource());
                assertThat(orders.source.queryForObject("SELECT status FROM outbox_event", String.class))
                        .isEqualTo("PROCESSING");
                release(group, 0, 201, inventory.source, ConsumerExecutionResult.PROCESSED);
                group.commitSync(Duration.ofSeconds(10));
                ShardHandoffKafka.assertOffsets(group, 1, 1);
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(45)).pollInterval(Duration.ofMillis(500))
                        .until(() -> orders.source.queryForObject(
                                "SELECT claimed_until<=CURRENT_TIMESTAMP(6) FROM outbox_event", Boolean.class));
                orders.copy(REPLAY);
                orders.freeze();
                orders.promote();
                assertThat(kafka.publisher(outbox(orders.target)).publishBatch(1)).isOne();
                release(group, 1, 201, inventory.source, ConsumerExecutionResult.DUPLICATED);
                group.commitSync(Duration.ofSeconds(10));
                ShardHandoffKafka.assertOffsets(group, 2, 2);
                assertThat(reserved(inventory.source, 11)).isEqualTo(2);
                assertThat(orders.target.queryForObject("SELECT status FROM outbox_event", String.class))
                        .isEqualTo("PUBLISHED");
            }
        });
    }

    private static MybatisPlusOutboxRepositorySupport outbox(JdbcTemplate db) throws Exception {
        return outbox(db, ignored -> {
        });
    }

    static MybatisPlusOutboxRepositorySupport outbox(JdbcTemplate db,
            java.util.function.Consumer<OutboxEvent> beforeReceipt) throws Exception {
        var config = new MybatisConfiguration();
        config.addMapper(OutboxEventMapper.class);
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(db.getDataSource());
        factory.setConfiguration(config);
        var session = new SqlSessionTemplate(factory.getObject());
        return new MybatisPlusOutboxRepositorySupport(session.getMapper(OutboxEventMapper.class),
                new ObjectMapper().findAndRegisterModules()) {
            @Override
            public boolean finishClaim(String token, OutboxEvent outcome) {
                beforeReceipt.accept(outcome);
                return super.finishClaim(token, outcome);
            }
        };
    }

    private static void request(JdbcTemplate db, String key, String type, String businessId) {
        db.update("""
                INSERT INTO idempotency_record(idempotency_key,request_id,business_type,business_id,operation,
                    owner_id,status,expires_at,created_at,updated_at)
                VALUES(?,?,?,?,?,'22','PROCESSING',UTC_TIMESTAMP(6)+INTERVAL 1 DAY,UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, key, key, type, businessId, key);
    }

    private static void sequence(JdbcTemplate db, String key) {
        db.update("INSERT INTO outbox_aggregate_sequence VALUES(?,1,UTC_TIMESTAMP(6))", key);
    }

    private static void event(JdbcTemplate db, String type, String aggregate, String key, long owner) {
        db.update("""
                INSERT INTO outbox_event(event_id,aggregate_type,aggregate_id,event_type,payload,status,retry_count,
                    next_retry_at,created_at,updated_at)
                VALUES('first',?,?,'changed',JSON_OBJECT(?,?),'NEW',0,
                       UTC_TIMESTAMP(6),UTC_TIMESTAMP(6),UTC_TIMESTAMP(6))
                """, type, aggregate, key, owner);
    }

    private static class Move {
        private final String namespace;
        private final String id = UUID.randomUUID().toString();
        private final ShardBaseLayout layout;
        private final PhysicalShardPlacement destination;
        private final MySqlShardSwitchVerifier verifier;
        private final JdbcTemplate source;
        private final JdbcTemplate target;

        Move(String namespace, String... names) {
            this.namespace = namespace;
            var rules = new HashMap<String, ShardBaseLayout.Table>();
            for (var name : names) {
                rules.put(name, new ShardBaseLayout.Table(name, 1));
            }
            layout = new ShardBaseLayout(8, KeyHash.MODULO_V1, "left", 1, "region", "cell", Map.of(), rules);
            destination =
                    new PhysicalShardPlacement("right", 1, "region", "cell", layout.placement(3).physicalTables());
            var config = new ShardSwitchCheckProperties();
            var primary = endpoint(SOURCE, layout.placement(3));
            var replica = endpoint(TARGET, destination);
            config.setEndpoints(List.of(primary, replica));
            config.setSharedMigrationId(UUID.fromString(id));
            verifier = new MySqlShardSwitchVerifier(config);
            source = deploy(primary);
            target = deploy(replica);
        }

        private Endpoint endpoint(MySqlContractDatabase database, PhysicalShardPlacement placement) {
            var data = database.dataSource();
            var admin = new JdbcTemplate(new DriverManagerDataSource(data.getUrl(), "root", data.getPassword()));
            var identity = UUID.fromString(admin.queryForObject("SELECT @@server_uuid", String.class));
            String schema = "business_" + namespace + "_" + id.substring(0, 8);
            admin.execute("CREATE DATABASE `" + schema + "`");
            return new Endpoint(namespace, 3, placement, identity, "127.0.0.1",
                    URI.create(data.getUrl().substring(5)).getPort(), schema, "root", data.getPassword());
        }

        private JdbcTemplate deploy(Endpoint endpoint) {
            var db = new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + endpoint.port() + "/" + endpoint.schema(),
                    endpoint.username(), endpoint.password());
            var scripts = Path.of("..", namespace, "src", "main", "resources", "db", "migration").toAbsolutePath()
                    .normalize();
            var result = Flyway.configure().dataSource(db).locations("filesystem:" + scripts).load().migrate();
            assertThat(result.migrationsExecuted).isPositive();
            return new JdbcTemplate(db);
        }

        private VirtualShardPlacement placement(ShardMigrationState phase) {
            return new VirtualShardPlacement(namespace, 3, 2, 1, phase, layout.placement(3),
                    phase == ShardMigrationState.ROLLED_BACK ? null : destination, null, Instant.EPOCH, id);
        }

        void prepare() throws SQLException {
            verifier.sourceFence(placement(ShardMigrationState.PREPARING), layout).run(SharedShardFence.Action.INSTALL,
                    () -> {
                    });
            copy(PREPARE);
        }

        void activate() throws SQLException {
            prepare();
            copy(BASELINE);
            freeze();
            promote();
        }

        void promote() throws SQLException {
            var frozen = placement(ShardMigrationState.CUTOVER_PENDING);
            assertThat(verifier.collect(frozen, layout, List.of(frozen)).fence().writesDrained()).isTrue();
            var observing = new VirtualShardPlacement(namespace, 3, 3, 2, ShardMigrationState.OBSERVING, destination,
                    layout.placement(3), null, Instant.EPOCH, id);
            verifier.handoff(observing, layout).run(SharedShardHandoff.Action.ACTIVATE, () -> {
            });
        }

        void freeze() throws SQLException {
            verifier.sourceFence(placement(ShardMigrationState.CUTOVER_PENDING), layout)
                    .run(SharedShardFence.Action.FREEZE, () -> {
                    });
        }

        SharedShardCopy.Result copy(SharedShardCopy.Action action) throws SQLException {
            var phase = switch (action) {
                case PREPARE -> ShardMigrationState.PREPARING;
                case BASELINE -> ShardMigrationState.COPYING;
                case REPLAY -> ShardMigrationState.CATCHING_UP;
                case DISCARD -> ShardMigrationState.ROLLED_BACK;
            };
            return verifier.copy(placement(phase), layout).run(action, () -> {
            });
        }
    }
}
