package com.emall.common.sharding;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.function.ToIntFunction;

final class ShardConnectionPoolMetrics {
    private ShardConnectionPoolMetrics() {
    }

    static void bind(MeterRegistry registry, RoutedDataSource owner,
            Map<String, ShardConnectionBudget.PoolAllocation> allocations) {
        if (registry == null) {
            return;
        }
        int maximumConnections =
                allocations.values().stream().mapToInt(ShardConnectionBudget.PoolAllocation::maximumPoolSize).sum();
        Gauge.builder("emall_db_connections_active", owner,
                source -> sum(source, HikariPoolMXBean::getActiveConnections))
                .description("Active connections across initialized local shard pools").register(registry);
        Gauge.builder("emall_db_connections_open", owner, source -> sum(source, HikariPoolMXBean::getTotalConnections))
                .description("Open shard connections, including idle sessions that still consume database capacity")
                .register(registry);
        Gauge.builder("emall_db_connections_pending", owner,
                source -> sum(source, HikariPoolMXBean::getThreadsAwaitingConnection))
                .description("Borrowers waiting for a connection across local shard pools").register(registry);
        Gauge.builder("emall_db_connection_utilization_ratio", owner,
                source -> maximumConnections == 0
                        ? 0
                        : sum(source, HikariPoolMXBean::getActiveConnections) / maximumConnections)
                .description("Active shard connections divided by the sum of allocated pool maxima").register(registry);
        Gauge.builder("emall_db_shard_pools_initialized", owner, source -> source.managedPools().stream()
                .filter(pool -> pool.initializedDataSource().isPresent()).count())
                .description("Number of initialized shard connection pools").register(registry);
    }

    private static double sum(RoutedDataSource source, ToIntFunction<HikariPoolMXBean> measure) {
        return source.managedPools().stream().map(LazyShardDataSource::initializedDataSource)
                .flatMap(java.util.Optional::stream).filter(HikariDataSource.class::isInstance)
                .map(HikariDataSource.class::cast).map(HikariDataSource::getHikariPoolMXBean)
                .filter(java.util.Objects::nonNull).mapToInt(measure).sum();
    }
}
