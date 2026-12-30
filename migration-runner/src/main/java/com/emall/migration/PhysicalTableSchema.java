package com.emall.migration;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

record PhysicalTableSchema(Map<String, List<List<String>>> columns, Map<String, List<List<String>>> indexes) {
    static String identifier(String name) {
        if (!name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")) {
            throw new IllegalArgumentException("invalid physical migration identifier: " + name);
        }
        return "`" + name + "`";
    }

    static PhysicalTableSchema inspect(Connection connection, String table) throws SQLException {
        return new PhysicalTableSchema(read(connection, table, """
                SELECT column_name, column_type, is_nullable, column_default, extra, generation_expression,
                       collation_name FROM information_schema.columns
                WHERE table_schema = DATABASE() AND table_name = ? ORDER BY ordinal_position
                """), read(connection, table, """
                SELECT index_name, non_unique, column_name, expression, sub_part, collation, index_type, is_visible
                FROM information_schema.statistics WHERE table_schema = DATABASE() AND table_name = ?
                ORDER BY index_name, seq_in_index
                """));
    }

    private static Map<String, List<List<String>>> read(Connection connection, String table, String sql)
            throws SQLException {
        Map<String, List<List<String>>> metadata = new LinkedHashMap<>();
        try (var query = connection.prepareStatement(sql)) {
            query.setString(1, table);
            try (var rows = query.executeQuery()) {
                int width = rows.getMetaData().getColumnCount();
                while (rows.next()) {
                    var fields = new ArrayList<String>(width - 1);
                    for (int i = 2; i <= width; i++) {
                        fields.add(rows.getString(i));
                    }
                    metadata.computeIfAbsent(rows.getString(1), ignored -> new ArrayList<>()).add(fields);
                }
            }
        }
        return metadata;
    }

    void ensure(Connection connection, String source, String table) throws SQLException {
        String quoted = identifier(table);
        try (var statement = connection.createStatement()) {
            MigrationDeadline.check();
            statement.execute("CREATE TABLE IF NOT EXISTS " + quoted + " LIKE " + identifier(source));
            var raw = inspect(connection, table);
            boolean paymentIntent = source.equals("payment_order") && indexes.containsKey(PaymentIntentIndex.NAME);
            var current = paymentIntent ? PaymentIntentIndex.logicalView(this, raw, table) : raw;
            if (equals(current) && !columns.isEmpty()) {
                return;
            }
            List<String> additions = new ArrayList<>();
            boolean order = source.equals("order_record") || source.equals("order_record_archive");
            verifyExisting(table, "column", columns, current.columns, switch (source) {
                case "inventory_reservation", "inventory_reservation_archive" -> Set.of("expiration_retry_at");
                case "user_account" -> Set.of("release_lookup_hash", "release_due_at", "release_completed",
                        "release_proof", "release_claim_token");
                case "order_record", "order_record_archive" -> Set.of("retry_attempts", "next_retry_at");
                case "idempotency_record", "idempotency_record_archive" -> Set.of("attempt_id");
                case "order_route_index" -> Set.of("publish_due_at");
                case "order_create_saga" -> Set.of("quantity");
                case "payment_refund_order" -> Set.of("next_attempt_at");
                case "payment_channel_statement", "payment_channel_statement_archive" ->
                    Set.of("reconcile_attempt", "review_required", "next_attempt_at");
                default -> Set.of();
            });
            verifyExisting(table, "index", indexes, current.indexes, switch (source) {
                case "inventory_reservation" -> Set.of("idx_reservation_due");
                case "user_account" -> Set.of("idx_user_release_due");
                case "order_record" -> Set.of("idx_order_due");
                case "payment_order" -> Set.of("uk_payment_order_intent");
                case "order_route_index" -> Set.of("idx_order_route_due");
                case "payment_refund_order" -> Set.of("idx_refund_due", "idx_refund_age");
                case "payment_channel_statement" -> Set.of("idx_statement_due");
                default -> Set.of();
            });
            if (order) {
                if (columns.containsKey("retry_attempts") && !current.columns.containsKey("retry_attempts")) {
                    additions.add("ADD COLUMN retry_attempts INT NOT NULL DEFAULT 0");
                }
                if (columns.containsKey("next_retry_at") && !current.columns.containsKey("next_retry_at")) {
                    additions.add("ADD COLUMN next_retry_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
                }
                if (indexes.containsKey("idx_order_due") && !current.indexes.containsKey("idx_order_due")) {
                    additions.add("ADD INDEX idx_order_due (status, next_retry_at, order_id)");
                }
            } else if (paymentIntent && !current.indexes.containsKey(PaymentIntentIndex.NAME)) {
                PaymentIntentIndex.install(connection, table, this, raw);
            }
            if (source.equals("inventory_reservation") || source.equals("inventory_reservation_archive")) {
                addMissing(additions, columns, current.columns, "expiration_retry_at",
                        "ADD COLUMN expiration_retry_at DATETIME(6) NULL");
                addMissing(additions, indexes, current.indexes, "idx_reservation_due",
                        "ADD INDEX idx_reservation_due (status, expiration_retry_at, expires_at, request_id)");
            } else if (source.equals("user_account")) {
                addMissing(additions, columns, current.columns, "release_lookup_hash",
                        "ADD COLUMN release_lookup_hash CHAR(64) NULL");
                addMissing(additions, columns, current.columns, "release_due_at",
                        "ADD COLUMN release_due_at TIMESTAMP(6) NULL");
                addMissing(additions, columns, current.columns, "release_completed",
                        "ADD COLUMN release_completed BOOLEAN NOT NULL DEFAULT FALSE");
                addMissing(additions, columns, current.columns, "release_proof",
                        "ADD COLUMN release_proof VARCHAR(128) NULL");
                addMissing(additions, columns, current.columns, "release_claim_token",
                        "ADD COLUMN release_claim_token VARCHAR(36) NULL");
                addMissing(additions, indexes, current.indexes, "idx_user_release_due",
                        "ADD INDEX idx_user_release_due (release_due_at, user_id)");
            } else if (source.equals("idempotency_record") || source.equals("idempotency_record_archive")) {
                addMissing(additions, columns, current.columns, "attempt_id", "ADD COLUMN attempt_id CHAR(36) NULL");
            } else if (source.equals("order_create_saga")) {
                addMissing(additions, columns, current.columns, "quantity", "ADD COLUMN quantity INT NULL");
            } else if (source.equals("order_route_index")) {
                addMissing(additions, columns, current.columns, "publish_due_at",
                        "ADD COLUMN publish_due_at TIMESTAMP(6) NULL");
                addMissing(additions, indexes, current.indexes, "idx_order_route_due",
                        "ADD INDEX idx_order_route_due (publish_due_at, order_id)");
            } else if (source.equals("payment_channel_statement")
                    || source.equals("payment_channel_statement_archive")) {
                addMissing(additions, columns, current.columns, "reconcile_attempt",
                        "ADD COLUMN reconcile_attempt BIGINT NOT NULL DEFAULT 0");
                addMissing(additions, columns, current.columns, "review_required",
                        "ADD COLUMN review_required BOOLEAN NOT NULL DEFAULT FALSE");
                addMissing(additions, columns, current.columns, "next_attempt_at",
                        "ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
                addMissing(additions, indexes, current.indexes, "idx_statement_due",
                        "ADD INDEX idx_statement_due (reconciled, review_required, next_attempt_at, statement_id)");
            } else if (source.equals("payment_refund_order")) {
                addMissing(additions, columns, current.columns, "next_attempt_at",
                        "ADD COLUMN next_attempt_at TIMESTAMP(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)");
                addMissing(additions, indexes, current.indexes, "idx_refund_due",
                        "ADD INDEX idx_refund_due (status, next_attempt_at, refund_id)");
                addMissing(additions, indexes, current.indexes, "idx_refund_age",
                        "ADD INDEX idx_refund_age (status, created_at)");
            }
            if (!additions.isEmpty()) {
                MigrationDeadline.check();
                statement.execute("ALTER TABLE " + quoted + " " + String.join(", ", additions)
                        + ", ALGORITHM=INPLACE, LOCK=NONE");
            }
            var after = inspect(connection, table);
            if (columns.isEmpty()
                    || !equals(paymentIntent ? PaymentIntentIndex.logicalView(this, after, table) : after)) {
                throw new SQLException("unrecognized column or index drift: " + table + " versus " + source);
            }
        } catch (SQLException ex) {
            throw new SQLException("physical schema upgrade blocked for " + table + ": " + ex.getMessage(), ex);
        }
    }

    private static void addMissing(List<String> additions, Map<String, ?> source, Map<String, ?> current, String name,
            String ddl) {
        if (source.containsKey(name) && !current.containsKey(name)) {
            additions.add(ddl);
        }
    }

    private static void verifyExisting(String table, String kind, Map<String, List<List<String>>> expected,
            Map<String, List<List<String>>> actual, Set<String> allowedMissing) throws SQLException {
        for (var item : actual.entrySet()) {
            if (!item.getValue().equals(expected.get(item.getKey()))) {
                throw new SQLException(kind + " drift on " + table + "." + item.getKey());
            }
        }
        for (String name : expected.keySet()) {
            if (!actual.containsKey(name) && !allowedMissing.contains(name)) {
                throw new SQLException("unrecognized missing " + kind + " on " + table + "." + name);
            }
        }
    }
}
