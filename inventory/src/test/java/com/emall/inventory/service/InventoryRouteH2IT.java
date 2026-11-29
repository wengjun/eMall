package com.emall.inventory.service;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class InventoryRouteH2IT extends InventoryRouteTransactionContract {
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
        return db;
    }
}
