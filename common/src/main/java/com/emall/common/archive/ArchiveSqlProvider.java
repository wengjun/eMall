package com.emall.common.archive;

import com.emall.common.sharding.ShardContext;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class ArchiveSqlProvider {
    private record Source(String key, String date, String eligible) {
    }

    private static final Map<String, Source> SOURCES = Map.of("inventory_reservation",
            new Source("request_id", "biz_date", "status IN ('RELEASED','REJECTED','CONFIRMED')"), "order_record",
            new Source("order_id", "biz_date", "status IN ('CANCELLED','CLOSED')"), "payment_order",
            new Source("payment_id", "biz_date", "status IN ('REFUNDED','CLOSED')"), "payment_ledger_entry",
            new Source("ledger_id", "biz_date", "TRUE"), "payment_channel_statement",
            new Source("statement_id", "biz_date", "reconciled=TRUE"), "payment_reconciliation_record",
            new Source("record_id", "biz_date", "status='MATCHED'"), "outbox_event",
            new Source("event_id", "updated_at", "status='PUBLISHED'"));
    private static final Pattern COLUMN = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*");

    static boolean supports(String table) {
        return SOURCES.containsKey(table);
    }

    static String physical(String logical) {
        String table = ShardContext.resolveTableName(logical);
        if (!COLUMN.matcher(table).matches() || !table.equals(ShardContext.resolveTableName(table))) {
            throw new IllegalArgumentException("invalid or ambiguous physical archive table");
        }
        return table;
    }

    public String lockKeys(Map<String, Object> parameters) {
        ArchiveRequest request = (ArchiveRequest) parameters.get("request");
        Source source = SOURCES.get(request.sourceTable());
        return """
                SELECT %s AS archive_key FROM %s
                WHERE shard_id=#{request.shardId} AND %s < #{request.cutoffDate} AND %s
                ORDER BY %s,%s LIMIT #{request.batchSize} FOR UPDATE
                """.formatted(source.key(), physical(request.sourceTable()), source.date(), source.eligible(),
                source.date(), source.key());
    }

    public String copyBatch(Map<String, Object> parameters) {
        ArchiveRequest request = (ArchiveRequest) parameters.get("request");
        var columns = String.join(",", columns(parameters));
        return """
                INSERT INTO %s (%s) SELECT %s FROM %s
                WHERE shard_id=#{request.shardId} AND %s IN (%s)
                """.formatted(physical(request.archiveTable()), columns, columns, physical(request.sourceTable()),
                SOURCES.get(request.sourceTable()).key(), keys(parameters));
    }

    public String deleteBatch(Map<String, Object> parameters) {
        ArchiveRequest request = (ArchiveRequest) parameters.get("request");
        var key = SOURCES.get(request.sourceTable()).key();
        // Reject truncation, case changes, and NULL conversions even under a permissive
        // SQL mode.
        var matches = columns(parameters).stream().map(c -> """
                ((s.%1$s IS NULL AND a.%1$s IS NULL) OR CAST(s.%1$s AS BINARY)=CAST(a.%1$s AS BINARY))
                """.formatted(c)).collect(Collectors.joining(" AND "));
        return """
                DELETE s FROM %s s JOIN %s a ON s.%s=a.%s
                WHERE s.shard_id=#{request.shardId} AND s.%s IN (%s) AND %s
                """.formatted(physical(request.sourceTable()), physical(request.archiveTable()), key, key, key,
                keys(parameters), matches);
    }

    private String keys(Map<String, Object> parameters) {
        int size = ((List<?>) parameters.get("keys")).size();
        return IntStream.range(0, size).mapToObj(i -> "#{keys[" + i + "].archive_key}")
                .collect(Collectors.joining(","));
    }

    private List<String> columns(Map<String, Object> parameters) {
        return ((List<?>) parameters.get("columns")).stream().map(column -> {
            if (!(column instanceof String name) || !COLUMN.matcher(name).matches()) {
                throw new IllegalArgumentException("invalid archive column");
            }
            return "`" + name + "`";
        }).toList();
    }
}
