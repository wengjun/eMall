package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;
import static com.emall.routing.MySqlShardSwitchVerifier.requireTime;

import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.VirtualShardPlacement;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

record MySqlShardDigest(long rows, String checksum) {
    private static final String COLUMNS = """
            SELECT c.column_name, k.ordinal_position
              FROM information_schema.columns c JOIN information_schema.tables t
                ON c.table_schema=t.table_schema AND c.table_name=t.table_name
              LEFT JOIN information_schema.key_column_usage k
                ON k.table_schema=c.table_schema AND k.table_name=c.table_name
               AND k.column_name=c.column_name AND k.constraint_name='PRIMARY'
             WHERE c.table_schema=DATABASE() AND c.table_name=? AND t.engine='InnoDB' AND t.table_type='BASE TABLE'
             ORDER BY c.ordinal_position
            """;

    static MySqlShardDigest compare(Connection primary, Connection replica, Map<String, String> tables, int maxRows,
            int segmentRows, long deadline) throws SQLException {
        var manifest = manifest(primary, replica, tables);
        var digest = MySqlShardSwitchVerifier.sha256();
        int rows = 0;
        for (var entry : manifest.entrySet()) {
            requireTime(deadline);
            String table = entry.getValue();
            byte[] definition = definition(primary, table);
            if (!Arrays.equals(definition, definition(replica, table))) {
                throw mismatch();
            }
            digest.update((byte) 'T');
            append(digest, entry.getKey().getBytes(StandardCharsets.UTF_8));
            append(digest, definition);
            var scan = describe(primary, table);
            if (!scan.equals(describe(replica, table))) {
                throw mismatch();
            }
            Boundary boundary = null;
            do {
                requireTime(deadline);
                int limit = Math.min(segmentRows, maxRows - rows + 1);
                String sql = scan.query(boundary, limit, "");
                try (var left = primary.prepareStatement(sql); var right = replica.prepareStatement(sql)) {
                    bind(left, boundary);
                    bind(right, boundary);
                    try (var source = left.executeQuery(); var target = right.executeQuery()) {
                        if (boundary != null) {
                            boundary.verify(source, scan.keyIndexes());
                            boundary.verify(target, scan.keyIndexes());
                        }
                        int count = compareSegment(source, target, scan.columns().size(), digest, limit, deadline);
                        rows += count;
                        if (rows > maxRows) {
                            throw conflict("verification exceeds the row budget");
                        }
                        boundary = count == limit ? Boundary.capture(source, scan.keyIndexes()) : null;
                    }
                }
            } while (boundary != null);
        }
        if (!manifest.equals(manifest(primary, replica, tables))) {
            throw conflict("schema inventory changed during verification");
        }
        requireTime(deadline);
        return new MySqlShardDigest(rows, HexFormat.of().formatHex(digest.digest()));
    }

    private static Map<String, String> manifest(Connection primary, Connection replica, Map<String, String> tables)
            throws SQLException {
        var names = schemaTables(primary);
        if (!names.equals(schemaTables(replica))) {
            throw conflict("database table inventories differ");
        }
        return includeUnrouted(tables, names);
    }

    static Map<String, String> includeUnrouted(Map<String, String> tables, Set<String> names) {
        var mapped = new HashSet<>(tables.values());
        if (mapped.size() != tables.size() || !names.containsAll(mapped)) {
            throw conflict("configured business tables are absent or aliased");
        }
        var result = new TreeMap<>(tables);
        // The reserved prefix cannot collide with an approved logical identifier.
        for (String name : names) {
            if (!mapped.contains(name)) {
                result.put("aux:" + name, name);
            }
        }
        return result;
    }

    private static Set<String> schemaTables(Connection connection) throws SQLException {
        // MySQL silently hides objects from accounts with only table grants.
        try (var statement = connection.createStatement(); var grant = statement.executeQuery("""
                SELECT 1 FROM information_schema.schema_privileges
                 WHERE table_schema=DATABASE() AND privilege_type='SELECT'
                   AND grantee=CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',1)), '@',
                                      QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',-1)))
                """)) {
            if (!grant.next()) {
                throw conflict("verification requires a direct schema SELECT grant");
            }
        }
        var names = new HashSet<String>();
        try (var statement = connection.createStatement(); var rs = statement.executeQuery("""
                SELECT table_name,table_type,engine FROM information_schema.tables
                 WHERE table_schema=DATABASE() LIMIT 4097
                """)) {
            while (rs.next()) {
                String table = rs.getString(1);
                if (!"BASE TABLE".equals(rs.getString(2)) || !"InnoDB".equals(rs.getString(3))
                        || !ShardSwitchCheckProperties.Endpoint.identifier(table) || !names.add(table)
                        || names.size() > 4096) {
                    throw conflict("verification requires a bounded schema of InnoDB base tables");
                }
            }
        }
        return names;
    }

    static ShardSliceAudit.Snapshot slice(Connection db, VirtualShardPlacement migration, ShardBaseLayout layout,
            PhysicalShardPlacement location, int maxRows, int segmentRows, long deadline) throws SQLException {
        return slice(db, migration, layout, location, maxRows, segmentRows, deadline, null, null);
    }

    @FunctionalInterface
    interface RowVisitor {
        void accept(String logical, Scan scan, ResultSet row) throws SQLException;
    }

    static ShardSliceAudit.Snapshot slice(Connection db, VirtualShardPlacement migration, ShardBaseLayout layout,
            PhysicalShardPlacement location, int maxRows, int segmentRows, long deadline, Set<Long> owners,
            RowVisitor visitor) throws SQLException {
        var results = new TreeMap<String, ShardSliceAudit.Table>();
        int scanned = 0;
        // Parent rows must be visible before a child trigger resolves its business
        // owner.
        var ordered = new ArrayList<>(new TreeMap<>(location.physicalTables()).entrySet());
        ordered.sort(java.util.Comparator.comparingInt(e -> ShardTransferTables.copyOrder(e.getKey())));
        for (var entry : ordered) {
            requireTime(deadline);
            String logical = entry.getKey();
            var scan = describe(db, entry.getValue());
            var digest = MySqlShardSwitchVerifier.sha256();
            for (var field : scan.columns()) {
                append(digest, field.getBytes(StandardCharsets.UTF_8));
            }
            String projection = "," + ShardSliceAudit.ownerExpression(migration, location, logical);
            int matched = 0;
            Boundary boundary = null;
            do {
                requireTime(deadline);
                int limit = Math.min(segmentRows, maxRows - scanned + 1);
                try (var statement = db.prepareStatement(scan.query(boundary, limit, projection))) {
                    bind(statement, boundary);
                    try (var data = statement.executeQuery()) {
                        if (boundary != null) {
                            boundary.verify(data, scan.keyIndexes());
                        }
                        boundary = null;
                        for (int i = 1; i <= limit && data.next(); i++) {
                            requireTime(deadline);
                            if (++scanned > maxRows) {
                                throw conflict("shared table scan exceeds the row budget");
                            }
                            String owner = data.getString(scan.columns().size() + 1);
                            if (ShardSliceAudit.belongs(layout, migration.virtualShard(), owner)
                                    && (owners == null || owners.contains(Long.valueOf(owner)))) {
                                matched++;
                                digest.update((byte) 'R');
                                for (int col = 1; col <= scan.columns().size(); col++) {
                                    append(digest, data.getBytes(col));
                                }
                                if (visitor != null) {
                                    visitor.accept(logical, scan, data);
                                }
                            }
                            if (i == limit) {
                                boundary = Boundary.capture(data, scan.keyIndexes());
                            }
                        }
                    }
                }
            } while (boundary != null);
            results.put(logical, new ShardSliceAudit.Table(matched, HexFormat.of().formatHex(digest.digest())));
        }
        return new ShardSliceAudit.Snapshot(scanned, results);
    }

    private static int compareSegment(ResultSet source, ResultSet target, int fields, MessageDigest digest, int limit,
            long deadline) throws SQLException {
        for (int count = 0; count < limit; count++) {
            requireTime(deadline);
            boolean present = source.next();
            if (present != target.next()) {
                throw mismatch();
            }
            if (!present) {
                return count;
            }
            appendVerifiedRow(digest, source, target, fields);
        }
        return limit;
    }

    static String structure(Connection db, String table) throws SQLException {
        String ddl = new String(definition(db, table), StandardCharsets.UTF_8);
        String prefix = "CREATE TABLE " + quote(table) + " (";
        if (!ddl.startsWith(prefix)) {
            throw conflict("unexpected routed table definition");
        }
        return ddl.substring(prefix.length());
    }

    private static byte[] definition(Connection connection, String table) throws SQLException {
        // Column metadata alone omits composite constraints and index definitions.
        try (var query = connection.createStatement();
                var definition = query.executeQuery("SHOW CREATE TABLE " + quote(table))) {
            if (!definition.next() || definition.getBytes(2) == null) {
                throw conflict("table definition is not available");
            }
            return definition.getBytes(2);
        }
    }

    private static Scan describe(Connection connection, String table) throws SQLException {
        var columns = new ArrayList<String>();
        var key = new TreeMap<Integer, Integer>();
        try (var statement = connection.prepareStatement(COLUMNS)) {
            statement.setString(1, table);
            try (var metadata = statement.executeQuery()) {
                while (metadata.next()) {
                    columns.add(quote(metadata.getString(1)));
                    int position = metadata.getInt(2);
                    if (position > 0) {
                        key.put(position, columns.size());
                    }
                }
            }
        }
        if (key.isEmpty()) {
            throw conflict("every verified table must be an InnoDB table with a primary key");
        }
        return new Scan(quote(table), columns, List.copyOf(key.values()));
    }

    record Scan(String table, List<String> columns, List<Integer> keyIndexes) {
        String query(Boundary boundary, int limit, String projection) {
            var keys = keyIndexes.stream().map(i -> columns.get(i - 1)).toList();
            String where = boundary != null ? " WHERE " + fromKey(keys, boundary, 0) : "";
            return "SELECT " + String.join(",", columns) + projection + " FROM " + table + where + " ORDER BY "
                    + String.join(",", keys) + " LIMIT " + (boundary != null ? limit + 1 : limit);
        }

        // Use index ranges instead of OFFSET for composite keys.
        private String fromKey(List<String> keys, Boundary boundary, int i) {
            String key = keys.get(i);
            String parameter = boundary.values()[i] instanceof BigInteger ? "CAST(? AS UNSIGNED)" : "?";
            if (i == keys.size() - 1) {
                return key + " >= " + parameter;
            }
            return key + " > " + parameter + " OR (" + key + " = " + parameter + " AND ("
                    + fromKey(keys, boundary, i + 1) + "))";
        }
    }

    private static void bind(PreparedStatement statement, Boundary boundary) throws SQLException {
        statement.setFetchSize(Integer.MIN_VALUE);
        if (boundary != null) {
            int parameter = 1;
            for (int i = 0; i < boundary.values().length; i++) {
                Object value = boundary.values()[i];
                // Keep BIGINT UNSIGNED out of floating-point comparisons.
                if (value instanceof BigInteger) {
                    value = value.toString();
                }
                statement.setObject(parameter++, value);
                if (i + 1 < boundary.values().length) {
                    statement.setObject(parameter++, value);
                }
            }
        }
    }

    private record Boundary(Object[] values, byte[][] bytes) {
        static Boundary capture(ResultSet row, List<Integer> indexes) throws SQLException {
            var values = new Object[indexes.size()];
            var bytes = new byte[indexes.size()][];
            for (int i = 0; i < indexes.size(); i++) {
                values[i] = row.getObject(indexes.get(i));
                bytes[i] = row.getBytes(indexes.get(i));
            }
            return new Boundary(values, bytes);
        }

        // Reject lossy cursor conversions instead of skipping rows.
        void verify(ResultSet row, List<Integer> indexes) throws SQLException {
            if (!row.next() || !Arrays.deepEquals(bytes, capture(row, indexes).bytes())) {
                throw conflict("segment boundary changed during verification");
            }
        }
    }

    private static BusinessException mismatch() {
        return conflict("database row counts and checksums differ");
    }

    static String quote(String name) {
        if (!ShardSwitchCheckProperties.Endpoint.identifier(name)) {
            throw conflict("unsupported table or column identifier");
        }
        return "`" + name + "`";
    }

    private static void appendVerifiedRow(MessageDigest digest, ResultSet source, ResultSet target, int fields)
            throws SQLException {
        digest.update((byte) 'R');
        for (int column = 1; column <= fields; column++) {
            byte[] value = source.getBytes(column);
            if (!Arrays.equals(value, target.getBytes(column))) {
                throw mismatch();
            }
            append(digest, value);
        }
    }

    private static void append(MessageDigest digest, byte[] value) {
        // Keep NULL, empty bytes, and neighboring field boundaries distinct.
        int length = value == null ? -1 : value.length;
        digest.update((byte) (length >>> 24));
        digest.update((byte) (length >>> 16));
        digest.update((byte) (length >>> 8));
        digest.update((byte) length);
        if (value != null) {
            digest.update(value);
        }
    }
}
