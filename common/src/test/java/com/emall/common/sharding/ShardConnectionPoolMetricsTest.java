package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ShardConnectionPoolMetricsTest {
    @Test
    void observesManagedPoolLifetimeWithoutOpeningIdleShards() throws Exception {
        var jdbc = mock(HikariDataSource.class);
        var pool = mock(HikariPoolMXBean.class);
        when(jdbc.getHikariPoolMXBean()).thenReturn(pool);
        when(pool.getActiveConnections()).thenReturn(1);
        when(pool.getTotalConnections()).thenReturn(2);
        when(pool.getThreadsAwaitingConnection()).thenReturn(3);
        var first = new LazyShardDataSource(() -> jdbc);
        var cold = new LazyShardDataSource(() -> {
            throw new AssertionError("Scraping metrics must not start a shard pool");
        });
        var registry = new SimpleMeterRegistry();
        try (var owner = new RoutedDataSource()) {
            owner.manage(List.of(first, cold));
            ShardConnectionPoolMetrics.bind(registry, owner, Map.of("a", new ShardConnectionBudget.PoolAllocation(2, 0),
                    "b", new ShardConnectionBudget.PoolAllocation(2, 0)));
            assertThat(registry.get("emall_db_connections_open").gauge().value()).isZero();
            first.initialize();
            assertThat(registry.get("emall_db_connections_open").gauge().value()).isEqualTo(2);
            assertThat(registry.get("emall_db_connections_active").gauge().value()).isOne();
            assertThat(registry.get("emall_db_connections_pending").gauge().value()).isEqualTo(3);
            assertThat(registry.get("emall_db_connection_utilization_ratio").gauge().value()).isEqualTo(0.25);
            assertThat(registry.get("emall_db_shard_pools_initialized").gauge().value()).isOne();
            owner.close();
            assertThat(registry.get("emall_db_connections_open").gauge().value()).isZero();
        } finally {
            registry.close();
        }
    }
}
