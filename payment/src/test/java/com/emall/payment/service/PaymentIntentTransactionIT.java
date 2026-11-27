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
                new ClassPathResource("db/migration/V10__payment_route_index.sql")).execute(db);
        var sql = new JdbcTemplate(db);
        sql.execute("ALTER TABLE payment_order ADD active_order BIGINT GENERATED ALWAYS AS "
                + "(CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END)");
        sql.execute("CREATE UNIQUE INDEX uk_payment_order_intent ON payment_order(active_order)");
        return db;
    }
}
