package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;

import com.emall.common.sharding.PhysicalShardPlacement;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

// These tables live in the same physical database but are not split into numbered tables.
final class ShardTransferTables {
    private ShardTransferTables() {
    }

    static PhysicalShardPlacement include(String namespace, PhysicalShardPlacement base) {
        var extra = switch (namespace) {
            case "product" -> Set.of("outbox_aggregate_sequence");
            case "inventory" -> Set.of("inventory_stock_ledger", "idempotency_record", "outbox_event",
                    "outbox_aggregate_sequence", "processed_message", "consumed_aggregate_version",
                    "inventory_reservation_archive", "idempotency_record_archive", "outbox_event_archive");
            case "order" -> Set.of("order_route_index", "idempotency_record", "outbox_aggregate_sequence",
                    "processed_message", "consumed_aggregate_version", "order_record_archive",
                    "idempotency_record_archive", "outbox_event_archive");
            case "payment" -> Set.of("payment_route_index", "payment_refund_order", "idempotency_record",
                    "outbox_event", "outbox_aggregate_sequence", "payment_order_archive",
                    "payment_ledger_entry_archive", "payment_channel_statement_archive",
                    "payment_reconciliation_record_archive", "idempotency_record_archive", "outbox_event_archive");
            default -> throw conflict("unsupported shared database namespace");
        };
        var tables = new TreeMap<>(base.physicalTables());
        var names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        names.addAll(tables.values());
        if (names.size() != tables.size()) {
            throw conflict("ambiguous physical table aliases");
        }
        for (String name : extra) {
            if (!names.add(name) || tables.putIfAbsent(name, name) != null) {
                throw conflict("auxiliary table aliases an existing table");
            }
        }
        return new PhysicalShardPlacement(base.databaseName(), base.databaseIndex(), base.regionId(), base.cellId(),
                tables);
    }

    static int copyOrder(String logical) {
        return switch (logical) {
            case "order_record", "payment_order", "order_route_index", "payment_route_index",
                    "inventory_stock_ledger" ->
                0;
            default -> 1;
        };
    }

    static String sequence(String namespace, String prefix) {
        String aggregate = switch (namespace) {
            case "product" -> "Product:";
            case "order" -> "Order:";
            case "payment" -> "Payment:";
            case "inventory" -> "InventoryReservation:";
            default -> throw conflict("unknown event sequence owner");
        };
        String key = prefix + "aggregate_key";
        String suffix = "SUBSTRING(" + key + "," + (aggregate.length() + 1) + ")";
        var owner = switch (namespace) {
            case "product" -> suffix;
            case "order" -> route("order", suffix, prefix);
            case "payment" -> route("payment", suffix, prefix);
            case "inventory" ->
                // Split reservations may produce many ledger rows. More than one SKU is
                // ambiguous.
                "(SELECT DISTINCT l.sku_id FROM inventory_stock_ledger l WHERE l.operation='STOCK_RESERVED'"
                        + " AND l.request_id=" + suffix + lock(prefix) + ")";
            default -> throw conflict("unknown event sequence owner");
        };
        return "CASE WHEN BINARY LEFT(" + key + "," + aggregate.length() + ")=BINARY '" + aggregate + "' THEN " + owner
                + " END";
    }

    static String paymentRequest(String prefix) {
        String type = prefix + "business_type";
        String id = prefix + "business_id";
        return "CASE WHEN " + type + "='Payment' THEN " + id + " WHEN " + type
                + " IN ('PaymentRefund','PaymentCallback') THEN " + route("payment", id, prefix) + " END";
    }

    private static String route(String domain, String textId, String prefix) {
        String field = domain.equals("order") ? "user_id" : "order_id";
        String key = "r." + domain + "_id";
        // Keep the indexed numeric comparison exact for Snowflake IDs and reject
        // noncanonical aliases.
        return "(SELECT r." + field + " FROM " + domain + "_route_index r WHERE " + key + "=CAST(" + textId
                + " AS SIGNED) AND BINARY CAST(" + key + " AS CHAR)=BINARY " + textId + lock(prefix) + ")";
    }

    private static String lock(String prefix) {
        return prefix.isEmpty() ? "" : " FOR SHARE";
    }
}
