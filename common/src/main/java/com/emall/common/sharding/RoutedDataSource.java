package com.emall.common.sharding;

import java.util.List;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

public class RoutedDataSource extends AbstractRoutingDataSource implements AutoCloseable {
    private List<LazyShardDataSource> managedDataSources = List.of();

    void manage(List<LazyShardDataSource> dataSources) {
        this.managedDataSources = List.copyOf(dataSources);
    }

    List<LazyShardDataSource> managedPools() {
        return managedDataSources;
    }

    @Override
    protected Object determineCurrentLookupKey() {
        return ShardContext.current().map(ShardRoutingDecision::databaseName).orElse(null);
    }

    @Override
    public void close() throws Exception {
        Exception failure = null;
        for (var dataSource : managedDataSources) {
            try {
                dataSource.close();
            } catch (Exception exception) {
                if (failure == null) {
                    failure = exception;
                } else {
                    failure.addSuppressed(exception);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
