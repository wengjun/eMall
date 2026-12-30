package com.emall.migration;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

final class PaymentIntentIndex {
    static final String NAME = "uk_payment_order_intent";
    private static final String COLUMN = "emall_active_intent_order_id";

    private PaymentIntentIndex() {
    }

    static void install(Connection db, String table, PhysicalTableSchema expected, PhysicalTableSchema current)
            throws SQLException {
        String alter = "ALTER TABLE " + PhysicalTableSchema.identifier(table);
        try (var ddl = db.createStatement()) {
            // InnoDB cannot add a hidden virtual column and its functional index together
            // online.
            if (!current.columns().containsKey(COLUMN)) {
                MigrationDeadline.check();
                ddl.execute(alter + " ADD COLUMN " + COLUMN + " BIGINT GENERATED ALWAYS AS "
                        + "(CASE WHEN status = 'CLOSED' THEN NULL ELSE order_id END) VIRTUAL INVISIBLE,"
                        + " ALGORITHM=INPLACE, LOCK=NONE");
            }
            logicalView(expected, PhysicalTableSchema.inspect(db, table), table);
            MigrationDeadline.check();
            ddl.execute(alter + " ADD UNIQUE INDEX " + NAME + " (" + COLUMN + "), ALGORITHM=INPLACE, LOCK=NONE");
        }
    }

    static PhysicalTableSchema logicalView(PhysicalTableSchema expected, PhysicalTableSchema actual, String table)
            throws SQLException {
        var helper = actual.columns().get(COLUMN);
        if (helper == null) {
            return actual;
        }
        var required = expected.indexes().get(NAME);
        if (expected.columns().containsKey(COLUMN) || required == null || required.size() != 1
                || required.get(0).get(2) == null || required.get(0).get(1) != null || helper.size() != 1) {
            throw new SQLException("unrecognized payment intent index drift: " + table);
        }
        var column = helper.get(0);
        String expression = required.get(0).get(2);
        if (!"bigint".equals(column.get(0)) || !"YES".equals(column.get(1)) || column.get(2) != null
                || !"VIRTUAL GENERATED INVISIBLE".equals(column.get(3)) || !expression.equals(column.get(4))
                || column.get(5) != null) {
            throw new SQLException("generated payment intent column drift on " + table + "." + COLUMN);
        }
        var columns = new LinkedHashMap<>(actual.columns());
        columns.remove(COLUMN);
        var indexes = new LinkedHashMap<>(actual.indexes());
        var installed = indexes.get(NAME);
        if (installed != null) {
            if (installed.size() != 1 || !Objects.equals(COLUMN, installed.get(0).get(1))
                    || installed.get(0).get(2) != null) {
                throw new SQLException("payment intent index drift on " + table + "." + NAME);
            }
            var key = new ArrayList<>(installed.get(0));
            key.set(1, null);
            key.set(2, expression);
            indexes.put(NAME, List.of(key));
        }
        return new PhysicalTableSchema(columns, indexes);
    }
}
