package com.emall.inventory.repository;

import org.flywaydb.core.Flyway;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

@TestConfiguration(proxyBeanMethods = false)
class LegacyInventoryFixture {
    static final long SKU = 9830;

    @Bean
    InventoryReadCheckpoint inventoryReadCheckpoint() {
        return new InventoryReadCheckpoint();
    }

    @Bean
    com.baomidou.mybatisplus.extension.plugins.inner.DynamicTableNameInnerInterceptor shardTables() {
        return new com.emall.common.sharding.ShardRoutingAutoConfiguration().shardDynamicTableNameInnerInterceptor();
    }

    @Bean
    FlywayMigrationStrategy populatedInventoryMigration() {
        return migrations -> {
            var config = migrations.getConfiguration();
            Flyway.configure().configuration(config).target("9").load().migrate();
            var sql = new JdbcTemplate(config.getDataSource());
            sql.update("INSERT INTO inventory_item(sku_id,total,reserved,sold,updated_at) VALUES (?,100,8,12,NOW(6))",
                    SKU);
            sql.update("INSERT INTO inventory_bucket(sku_id,bucket_no,total,reserved,sold,updated_at) "
                    + "VALUES (?,0,30,2,3,NOW(6)),(?,1,30,4,3,NOW(6))", SKU, SKU);
            reservation(sql, "old-base-hold", null, 8, "RESERVED");
            reservation(sql, "old-base-sale", null, 12, "CONFIRMED");
            reservation(sql, "old-b0-hold", 0, 2, "RESERVED");
            reservation(sql, "old-b0-sale", 0, 3, "CONFIRMED");
            reservation(sql, "old-b1-hold", 1, 4, "RESERVED");
            reservation(sql, "old-b1-sale", 1, 3, "CONFIRMED");
            migrations.migrate();
            migrations.migrate();
        };
    }

    private static void reservation(JdbcTemplate sql, String request, Integer bucket, int quantity, String status) {
        sql.update(
                "INSERT INTO inventory_reservation(request_id,sku_id,quantity,bucket_no,status,reason,"
                        + "expires_at,created_at,updated_at) VALUES (?,?,?,?,?,'',NOW(6)+INTERVAL 1 DAY,NOW(6),NOW(6))",
                request, SKU, quantity, bucket, status);
    }
}
