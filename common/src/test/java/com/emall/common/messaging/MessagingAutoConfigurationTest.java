package com.emall.common.messaging;

import static org.assertj.core.api.Assertions.assertThat;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class MessagingAutoConfigurationTest {
    @Test
    void registersBothDurableStoresBeforeScannedMapperProxiesExist() {
        var configuration = new MybatisConfiguration(new Environment("test", new SpringManagedTransactionFactory(),
                new DriverManagerDataSource("jdbc:h2:mem:message_config")));
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MessagingAutoConfiguration.class))
                .withBean(SqlSessionFactory.class, () -> new MybatisSqlSessionFactoryBuilder().build(configuration))
                .run(context -> {
                    assertThat(context.getBean(ProcessedMessageRepository.class))
                            .isInstanceOf(MybatisPlusProcessedMessageRepositorySupport.class);
                    assertThat(context.getBean(AggregateVersionGuard.class))
                            .isInstanceOf(MybatisPlusAggregateVersionGuard.class);
                });
    }

    @Test
    void inMemoryStoresRequireExplicitOptIn() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MessagingAutoConfiguration.class))
                .withPropertyValues("emall.storage=memory").run(context -> {
                    assertThat(context.getBean(ProcessedMessageRepository.class))
                            .isInstanceOf(InMemoryProcessedMessageRepository.class);
                    assertThat(context).hasSingleBean(AggregateVersionGuard.class);
                    assertThat(context.getBean(AggregateVersionGuard.class))
                            .isInstanceOf(InMemoryAggregateVersionGuard.class);
                });
    }

    @Test
    void missingDatabaseNeverSilentlySelectsLocalDeduplicationInJdbcMode() {
        new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(MessagingAutoConfiguration.class))
                .withPropertyValues("emall.storage=jdbc").run(context -> {
                    assertThat(context).doesNotHaveBean(ProcessedMessageRepository.class);
                    assertThat(context).doesNotHaveBean(AggregateVersionGuard.class);
                });
    }
}
