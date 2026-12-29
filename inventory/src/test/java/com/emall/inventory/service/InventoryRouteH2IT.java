package com.emall.inventory.service;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

public class InventoryRouteH2IT extends InventoryRouteTransactionContract {
    @Override
    String nonUtcSession() {
        return "SET TIME ZONE '+08:00'";
    }

    @Override
    DataSource database() throws java.io.IOException {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa",
                "");
        var utf8 = java.nio.charset.StandardCharsets.UTF_8;
        String schema = new ClassPathResource("db/migration/V1__init_inventory.sql").getContentAsString(utf8)
                .replace("UTC_TIMESTAMP(6)", "CURRENT_TIMESTAMP(6)");
        new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(schema.getBytes(utf8)))
                .execute(db);
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE ALIAS UTC_TIMESTAMP FOR 'com.emall.inventory.service.InventoryRouteH2IT.utcTimestamp'");
        sql.execute("ALTER TABLE inventory_reservation ADD expiration_retry_at DATETIME(6) NULL");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V9__processed_message.sql")).execute(db);
        sql.execute("""
                CREATE TABLE consumed_aggregate_version (consumer_aggregate_id VARCHAR(320) PRIMARY KEY,
                consumer_name VARCHAR(64), aggregate_type VARCHAR(64), aggregate_id VARCHAR(128),
                aggregate_version BIGINT, event_id VARCHAR(128), updated_at TIMESTAMP(6))
                """);
        sql.execute("ALTER TABLE inventory_item ADD inventory_mode VARCHAR(32) DEFAULT 'SINGLE_ROW' NOT NULL");
        sql.execute("ALTER TABLE inventory_item ADD version BIGINT DEFAULT 0 NOT NULL");
        sql.execute("""
                CREATE TABLE inventory_stock_ledger (ledger_id VARCHAR(192) PRIMARY KEY, sku_id BIGINT,
                    request_id VARCHAR(128), operation VARCHAR(32), bucket_no INT, total_delta BIGINT,
                    reserved_delta BIGINT, sold_delta BIGINT, created_at TIMESTAMP(6))
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V14__consumer_shard_owner.sql")).execute(db);
        return db;
    }
    public static java.time.LocalDateTime utcTimestamp(java.sql.Connection connection, int precision)
            throws java.sql.SQLException {
        try (var query = connection.createStatement(); var result = query.executeQuery("SELECT CURRENT_TIMESTAMP(6)")) {
            result.next();
            return result.getObject(1, java.time.OffsetDateTime.class).withOffsetSameInstant(java.time.ZoneOffset.UTC)
                    .toLocalDateTime();
        }
    }
}
