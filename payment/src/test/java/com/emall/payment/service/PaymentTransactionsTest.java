package com.emall.payment.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class PaymentTransactionsTest {
    private final ApplicationContextRunner context =
            new ApplicationContextRunner().withUserConfiguration(PaymentTransactions.class);

    @Test
    void refusesJdbcWritesWithoutATransactionManager() {
        context.run(app -> {
            assertThat(app).hasFailed();
            assertThat(app.getStartupFailure()).hasRootCauseMessage("JDBC writes require a transaction manager");
        });
    }

    @Test
    void allowsAnExplicitInMemoryStoreWithoutATransactionManager() {
        context.withPropertyValues("emall.storage=memory").run(app -> {
            assertThat(app).hasSingleBean(PaymentTransactions.class);
            assertThat(app.getBean(PaymentTransactions.class).execute(() -> 42)).isEqualTo(42);
        });
    }
}
