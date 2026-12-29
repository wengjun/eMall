package com.emall.common.outbox;

import com.emall.common.sharding.ShardContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

// This is a scheduling hint, never a delivery acknowledgement. Only a successful claim can authorize a send.
public record OutboxScanPosition(int shardId, String aggregateType, String aggregateId, LocalDateTime createdAt,
        String eventId) {
    private record Partition(String database, String table) {
        static Partition current() {
            String database = ShardContext.current().map(route -> route.databaseName()).orElse("");
            return new Partition(database, ShardContext.resolveTableName("outbox_event"));
        }
    }

    static final class Cursors {
        private final Map<Partition, OutboxScanPosition> positions = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Partition, OutboxScanPosition> eldest) {
                return size() > 8192;
            }
        };

        synchronized OutboxScanPosition current() {
            return positions.get(Partition.current());
        }

        synchronized void advance(OutboxScanPosition previous, List<OutboxEventRecord> page, int limit,
                boolean fenced) {
            if (previous == null && !fenced) {
                return;
            }
            var partition = Partition.current();
            if (positions.get(partition) != previous) {
                return;
            }
            if (page.size() < limit) {
                positions.remove(partition);
                return;
            }
            var last = page.get(page.size() - 1);
            positions.put(partition, new OutboxScanPosition(last.getShardId(), last.getAggregateType(),
                    last.getAggregateId(), last.getCreatedAt(), last.getEventId()));
        }
    }
}
