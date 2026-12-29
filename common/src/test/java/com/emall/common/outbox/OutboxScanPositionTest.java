package com.emall.common.outbox;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;

import com.emall.common.sharding.ShardContext;
import com.emall.common.sharding.ShardRoutingDecision;
import com.emall.common.sharding.ShardWriteFencedException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OutboxScanPositionTest {
    @Test
    void onlyTheReservedServerSignalCanSkipAWrite() {
        var sql = new SQLException("localized", "45000", ShardWriteFencedException.MYSQL_ERROR);
        assertThat(ShardWriteFencedException.isDatabaseFence(new IllegalStateException(sql))).isTrue();
        var mapper = mock(OutboxEventMapper.class);
        var repository = new MybatisPlusOutboxRepositorySupport(mapper, new ObjectMapper()) {
        };
        for (var failure : List.of(new SQLException("Shard writes are fenced", "45000", 1644),
                new SQLException("timeout", "HY000", 1205), new SQLException("duplicate", "23000", 1062),
                new SQLException("wrong state", "HY000", ShardWriteFencedException.MYSQL_ERROR))) {
            var wrapped = new IllegalStateException(failure);
            org.mockito.Mockito.doThrow(wrapped).when(mapper).update(nullable(OutboxEventRecord.class), any());
            assertThatThrownBy(() -> repository.rescheduleFailed(Instant.EPOCH, 1)).isSameAs(wrapped);
        }
    }

    @Test
    void onlyTheWinningScanAdvancesAndEmptyPagesWrapIndependentlyByPhysicalTableAndDatabase() {
        var cursors = new OutboxScanPosition.Cursors();
        var head = new OutboxEventRecord();
        head.setAggregateId("first");
        head.setShardId(1);
        head.setAggregateType("Order");
        head.setEventId("blocked");
        head.setCreatedAt(LocalDateTime.of(2026, 12, 28, 0, 0));
        try (var ignored = ShardContext.use(route("left", "events_01"))) {
            cursors.advance(null, List.of(head), 1, false);
            assertThat(cursors.current()).isNull();
            cursors.advance(null, List.of(head), 1, true);
            var first = cursors.current();
            assertThat(first.aggregateId()).isEqualTo("first");
            head.setAggregateId("second");
            cursors.advance(first, List.of(head), 1, false);
            cursors.advance(first, List.of(), 1, false);
            assertThat(cursors.current().aggregateId()).isEqualTo("second");
        }
        try (var ignored = ShardContext.use(route("left", "events_02"))) {
            assertThat(cursors.current()).isNull();
        }
        try (var ignored = ShardContext.use(route("right", "events_01"))) {
            assertThat(cursors.current()).isNull();
        }
        try (var ignored = ShardContext.use(route("left", "events_01"))) {
            assertThat(cursors.current().aggregateId()).isEqualTo("second");
            cursors.advance(cursors.current(), List.of(), 1, false);
            assertThat(cursors.current()).isNull();
        }
    }

    private ShardRoutingDecision route(String database, String table) {
        return new ShardRoutingDecision("outbox_event", 1, 1, "cell", database, 0, Map.of("outbox_event", table));
    }
}
