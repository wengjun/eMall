package com.emall.payment.service;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PaymentIntentTransactionIT extends PaymentIntentDatabaseContract {
    @Override
    protected DataSource database() {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa",
                "");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V1__init_payment.sql"),
                new ClassPathResource("db/migration/V2__payment_ledger_reconciliation.sql"),
                new ClassPathResource("db/migration/V10__payment_route_index.sql")).execute(db);
        var sql = new JdbcTemplate(db);
        sql.execute(
                "CREATE TABLE payment_channel_statement_archive AS SELECT * FROM payment_channel_statement WHERE 1=0");
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V15__statement_reconciliation_queue.sql"))
                .execute(db);
        sql.execute("ALTER TABLE payment_order ADD active_order BIGINT GENERATED ALWAYS AS "
                + "(CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END)");
        sql.execute("CREATE UNIQUE INDEX uk_payment_order_intent ON payment_order(active_order)");
        sql.execute("DROP TABLE payment_ledger_entry");
        sql.execute("""
                CREATE TABLE payment_ledger_entry (ledger_id BIGINT PRIMARY KEY, payment_id BIGINT,
                order_id BIGINT, user_id BIGINT, direction VARCHAR(16), account_code VARCHAR(64),
                amount DECIMAL(18,2), currency VARCHAR(8),
                business_type VARCHAR(32), reference_id VARCHAR(128), created_at TIMESTAMP(6),
                UNIQUE(reference_id, account_code, direction))
                """);
        sql.execute("""
                CREATE TABLE payment_refund_order (refund_id BIGINT PRIMARY KEY, payment_id BIGINT,
                request_id VARCHAR(128) UNIQUE, channel VARCHAR(32), channel_refund_no VARCHAR(128),
                amount DECIMAL(18,2), status VARCHAR(32), reason VARCHAR(256), created_at TIMESTAMP(6),
                updated_at TIMESTAMP(6))
                """);
        new ResourceDatabasePopulator(new ClassPathResource("db/migration/V14__refund_retry_schedule.sql")).execute(db);
        return db;
    }
}
