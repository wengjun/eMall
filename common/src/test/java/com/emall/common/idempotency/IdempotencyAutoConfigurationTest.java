package com.emall.common.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class IdempotencyAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner().withConfiguration(
            AutoConfigurations.of(IdempotencyAutoConfiguration.class, MybatisPlusAutoConfiguration.class));

    @Test
    void jdbcDoesNotFallBackToLocalStateWhenItsTableIsUnavailable() {
        runner.withBean(DataSource.class, () -> new DriverManagerDataSource("jdbc:h2:mem:idempotency_config"))
                .withPropertyValues("emall.storage=jdbc").run(context -> {
                    assertThat(context.getBean(IdempotencyRepository.class))
                            .isInstanceOf(MybatisPlusIdempotencyRepositorySupport.class);
                    var service = context.getBean(IdempotencyService.class);
                    assertThatThrownBy(() -> service.begin(IdempotencyKey.of("payment", "7", "req", "pay"), "Payment",
                            "7", service.digest("payload"))).isInstanceOf(DataAccessException.class);
                });
    }

    @Test
    void databaseFreeApplicationsDoNotGetAnImplicitLocalExecutionGuard() {
        runner.run(context -> assertThat(context).doesNotHaveBean(IdempotencyService.class)
                .doesNotHaveBean(IdempotencyRepository.class));
        runner.withPropertyValues("emall.storage=jdbc").run(context -> assertThat(context)
                .doesNotHaveBean(IdempotencyService.class).doesNotHaveBean(IdempotencyRepository.class));
    }

    @Test
    void explicitMemoryAndCustomStoresRemainAvailable() {
        runner.withPropertyValues("emall.storage=memory").run(context -> {
            assertThat(context.getBean(IdempotencyRepository.class)).isInstanceOf(InMemoryIdempotencyRepository.class);
            assertThat(context).hasSingleBean(IdempotencyService.class);
        });
        var custom = new InMemoryIdempotencyRepository();
        runner.withBean(IdempotencyRepository.class, () -> custom).run(context -> {
            assertThat(context.getBean(IdempotencyRepository.class)).isSameAs(custom);
            assertThat(context).hasSingleBean(IdempotencyService.class);
        });
    }
}
