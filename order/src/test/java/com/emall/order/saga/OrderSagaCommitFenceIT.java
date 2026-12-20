package com.emall.order.saga;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.order.integration.InventoryClient;
import com.emall.order.repository.InMemoryOrderRepository;
import com.emall.order.transaction.OrderLocalTransaction;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.PlatformTransactionManager;

class OrderSagaCommitFenceIT {
    @Test
    void failedCommitRollsBackTheFenceAndRestartCannotReviveTheOldWriter() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1", "sa",
                "");
        var jdbc = new JdbcTemplate(ds);
        try {
            new ResourceDatabasePopulator(new ClassPathResource("db/migration/V12__order_create_saga.sql"),
                    new ClassPathResource("db/migration/V14__order_saga_version.sql"),
                    new ClassPathResource("db/migration/V19__order_saga_quantity.sql")).execute(ds);
            jdbc.execute("CREATE TABLE commit_witness (order_id BIGINT PRIMARY KEY)");
            var configuration = new MybatisConfiguration();
            configuration.addMapper(OrderSagaMapper.class);
            var factory = new MybatisSqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setConfiguration(configuration);
            var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(OrderSagaMapper.class);
            var state = new OrderSagaStateService(new MybatisPlusOrderSagaRepository(mapper));
            var inventory = mock(InventoryClient.class);
            when(inventory.cancelReservation("checkout", 3, 1)).thenReturn(new InventoryClient.InventoryReservation(
                    "checkout", 3, 0, "RELEASED", "CANCELLED_BEFORE_RESERVE", null, null, null));
            var saga = new OrderSagaCoordinator(state, new InMemoryOrderRepository(), inventory,
                    ShardRoutingOperations.noop());
            var beans = new DefaultListableBeanFactory();
            beans.registerSingleton("transactionManager", new DataSourceTransactionManager(ds));
            var tx = new OrderLocalTransaction(beans.getBeanProvider(PlatformTransactionManager.class),
                    beans.getBeanProvider(MeterRegistry.class), 3);
            var expected = saga.advance(saga.start(1, "checkout", 2, 1, 3, 1), OrderSagaStage.INVENTORY_RESERVED, null,
                    "checkout");
            assertThatThrownBy(() -> tx.execute("create", () -> {
                saga.advance(expected, OrderSagaStage.ORDER_PERSISTED, null, "checkout");
                jdbc.update("INSERT INTO commit_witness VALUES (?)", expected.orderId());
                throw new IllegalStateException("injected outbox failure");
            })).hasMessage("injected outbox failure");
            assertThat(state.require("checkout").version()).isEqualTo(expected.version());
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM commit_witness", Long.class)).isZero();
            assertThatThrownBy(() -> tx.execute("recovery", () -> {
                saga.recover(expected);
                return null;
            })).hasMessageContaining("outside a database transaction");
            org.mockito.Mockito.verifyNoInteractions(inventory);
            saga.recover(expected);
            var restarted = saga.start(4, "checkout", 5, 1, 3, 1);
            assertThat(restarted.status()).isEqualTo(OrderSagaStatus.RUNNING);
            assertThatThrownBy(() -> saga.advance(expected, OrderSagaStage.ORDER_PERSISTED, null, "checkout"))
                    .isInstanceOf(OrderSagaConcurrencyException.class);
            saga.compensateAfterRollback(expected, "stale writer");
            assertThat(state.require("checkout").version()).isEqualTo(restarted.version());
            assertThat(state.require("checkout").quantity()).isOne();
            assertThatThrownBy(() -> saga.start(6, "checkout", 7, 1, 3, 2))
                    .isInstanceOf(com.emall.common.exception.BusinessException.class);
            jdbc.update("UPDATE order_create_saga SET quantity=NULL, stage='INVENTORY_RESERVING'");
            saga.recover(state.require("checkout"));
            var quarantined = state.require("checkout");
            assertThat(quarantined.status()).isEqualTo(OrderSagaStatus.MANUAL_REVIEW);
            assertThat(quarantined.nextRetryAt()).isNull();
            org.mockito.Mockito.verify(inventory, org.mockito.Mockito.times(1)).cancelReservation("checkout", 3, 1);
        } finally {
            jdbc.execute("DROP ALL OBJECTS");
        }
    }
}
