package com.emall.common.sharding;

import java.util.function.Supplier;
import java.util.List;
import java.util.stream.IntStream;

public interface ShardRoutingOperations {
    <T> T execute(String logicalTable, long shardKey, Supplier<T> action);

    <T> T execute(String logicalTable, String shardKey, Supplier<T> action);

    default <T> T executeRead(String logicalTable, long shardKey, Supplier<T> action) {
        return execute(logicalTable, shardKey, action);
    }

    default <T> T executeRead(String logicalTable, String shardKey, Supplier<T> action) {
        return execute(logicalTable, shardKey, action);
    }

    default <T> T executePhysicalShard(String logicalTable, int shardIndex, Supplier<T> action) {
        return action.get();
    }

    default int physicalShardCount(String logicalTable) {
        return 1;
    }

    default List<String> writablePhysicalKeys(String logicalTable) {
        return IntStream.range(0, physicalShardCount(logicalTable)).mapToObj(Integer::toString).toList();
    }

    default <T> T withWritablePhysicalKey(String logicalTable, String key, Supplier<T> action, T unavailable) {
        return executePhysicalShard(logicalTable, Integer.parseInt(key), action);
    }

    static ShardRoutingOperations noop() {
        return new ShardRoutingOperations() {
            @Override
            public <T> T execute(String logicalTable, long shardKey, Supplier<T> action) {
                return action.get();
            }

            @Override
            public <T> T execute(String logicalTable, String shardKey, Supplier<T> action) {
                return action.get();
            }

        };
    }
}
