package com.emall.order.messaging;

import java.util.UUID;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

class PaymentEventConsumerTransactionIT extends PaymentConsumerTransactionContract {
    private DataSource dataSource;

    @Override
    protected DataSource dataSource() {
        dataSource = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                "sa", "");
        new ResourceDatabasePopulator(new ClassPathResource("payment-consumer-contract.sql")).execute(dataSource);
        return dataSource;
    }

    @AfterEach
    void releaseDatabase() {
        if (dataSource != null) {
            new JdbcTemplate(dataSource).execute("DROP ALL OBJECTS");
        }
    }
}
