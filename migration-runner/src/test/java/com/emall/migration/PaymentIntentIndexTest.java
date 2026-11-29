package com.emall.migration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PaymentIntentIndexTest {
    private static final String COLUMN = "emall_active_intent_order_id";
    private static final String EXPRESSION = "case when status = 'CLOSED' then null else order_id end";
    private static final PhysicalTableSchema TEMPLATE =
            new PhysicalTableSchema(Map.of(), Map.of(PaymentIntentIndex.NAME, List.of(key("0", null, EXPRESSION))));

    @Test
    void mapsOnlyTheRepresentationAndRetainsUniquenessAndVisibilityMetadata() throws SQLException {
        var equivalent = shard("VIRTUAL GENERATED INVISIBLE", EXPRESSION, "0");
        assertThat(PaymentIntentIndex.logicalView(TEMPLATE, equivalent, "shard")).isEqualTo(TEMPLATE);
        var nonUnique = shard("VIRTUAL GENERATED INVISIBLE", EXPRESSION, "1");
        assertThat(PaymentIntentIndex.logicalView(TEMPLATE, nonUnique, "shard")).isNotEqualTo(TEMPLATE);
        assertThat(PaymentIntentIndex.logicalView(TEMPLATE, TEMPLATE, "fresh_shard")).isSameAs(TEMPLATE);
    }

    @Test
    void rejectsASimilarlyNamedColumnWithDifferentSemantics() {
        for (var drift : List.of(shard("VIRTUAL GENERATED", EXPRESSION, "0"),
                shard("VIRTUAL GENERATED INVISIBLE", "order_id", "0"))) {
            assertThatThrownBy(() -> PaymentIntentIndex.logicalView(TEMPLATE, drift, "shard"))
                    .isInstanceOf(SQLException.class).hasMessageContaining("column drift");
        }
    }

    private static PhysicalTableSchema shard(String extra, String expression, String nonUnique) {
        return new PhysicalTableSchema(
                Map.of(COLUMN, List.of(Arrays.asList("bigint", "YES", null, extra, expression, null))),
                Map.of(PaymentIntentIndex.NAME, List.of(key(nonUnique, COLUMN, null))));
    }

    private static List<String> key(String nonUnique, String column, String expression) {
        return Arrays.asList(nonUnique, column, expression, null, "A", "BTREE", "YES");
    }
}
