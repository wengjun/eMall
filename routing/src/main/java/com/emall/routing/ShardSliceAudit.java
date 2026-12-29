package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.VirtualShardPlacement;
import java.util.Map;

// A read-only comparison of routed rows, never a cutover permit.
public record ShardSliceAudit(String migrationId, long mappingVersion, int virtualShard, String layoutSha256,
        Snapshot source, Snapshot target) {
    public record Snapshot(int scannedRows, Map<String, Table> routedTables) {
        public Snapshot {
            routedTables = Map.copyOf(routedTables);
        }
    }

    public record Table(int rows, String checksum) {
    }

    public boolean isSameRoutedData() {
        return source.routedTables().equals(target.routedTables());
    }

    static boolean belongs(ShardBaseLayout layout, int shard, String owner) {
        try {
            long key = Long.parseLong(owner);
            if (key > 0 && Long.toString(key).equals(owner)) {
                return layout.virtualShard(key) == shard;
            }
        } catch (NumberFormatException ignored) {
            // Do not include customer or transaction identifiers in errors.
        }
        throw conflict("cannot establish a canonical business owner for a row");
    }

    static String ownerExpression(VirtualShardPlacement migration, PhysicalShardPlacement location, String logical) {
        return ownerExpression(migration, location, logical, Row.SNAPSHOT);
    }

    enum Row {
        SNAPSHOT,
        OLD,
        NEW
    }

    static String ownerExpression(VirtualShardPlacement migration, PhysicalShardPlacement location, String logical,
            Row row) {
        String prefix = row == Row.SNAPSHOT ? "" : row.name() + ".";
        return switch (migration.namespace() + "/" + logical) {
            case "product/product", "inventory/inventory_item", "inventory/inventory_bucket",
                    "inventory/inventory_reservation", "inventory/inventory_reservation_archive",
                    "inventory/inventory_stock_ledger" ->
                prefix + "sku_id";
            case "order/order_record", "order/order_record_archive", "order/order_create_saga",
                    "order/order_route_index" ->
                prefix + "user_id";
            case "payment/payment_order", "payment/payment_order_archive", "payment/payment_ledger_entry",
                    "payment/payment_ledger_entry_archive", "payment/payment_route_index" ->
                prefix + "order_id";
            case "order/processed_message", "inventory/processed_message", "order/consumed_aggregate_version",
                    "inventory/consumed_aggregate_version" ->
                prefix + "shard_owner";
            case "order/idempotency_record", "order/idempotency_record_archive" ->
                "CASE WHEN " + prefix + "business_type='Order' THEN " + prefix + "business_id END";
            case "inventory/idempotency_record", "inventory/idempotency_record_archive" -> "CASE WHEN " + prefix
                    + "business_type IN ('InventoryStock','InventoryReservation') THEN " + prefix + "business_id END";
            case "payment/idempotency_record", "payment/idempotency_record_archive" ->
                ShardTransferTables.paymentRequest(prefix);
            // Archived statements can outlive the online payment.
            case "payment/payment_refund_order", "payment/payment_channel_statement_archive",
                    "payment/payment_reconciliation_record_archive" ->
                parent(location, logical, "payment_route_index", "payment_id", "order_id", prefix);
            case "order/outbox_aggregate_sequence", "payment/outbox_aggregate_sequence",
                    "inventory/outbox_aggregate_sequence", "product/outbox_aggregate_sequence" ->
                ShardTransferTables.sequence(migration.namespace(), prefix);
            case "order/order_payment_confirmation" ->
                parent(location, logical, "order_record", "order_id", "user_id", prefix);
            case "payment/payment_channel_statement", "payment/payment_reconciliation_record" ->
                parent(location, logical, "payment_order", "payment_id", "order_id", prefix);
            case "product/outbox_event" ->
                "CASE WHEN " + prefix + "aggregate_type='Product' THEN " + prefix + "aggregate_id END";
            case "payment/outbox_event", "payment/outbox_event_archive" ->
                "CASE WHEN " + prefix + "aggregate_type='Payment' THEN JSON_UNQUOTE(JSON_EXTRACT(" + prefix
                        + "payload, '$.orderId')) END";
            case "inventory/outbox_event", "inventory/outbox_event_archive" ->
                "CASE WHEN " + prefix + "aggregate_type='InventoryReservation' THEN JSON_UNQUOTE(JSON_EXTRACT(" + prefix
                        + "payload, '$.skuId')) END";
            case "order/outbox_event", "order/outbox_event_archive" -> "CASE WHEN " + prefix
                    + "aggregate_type='Order' THEN JSON_UNQUOTE(JSON_EXTRACT(" + prefix + "payload, '$.userId')) END";
            default -> throw conflict("no approved ownership rule for a routed table");
        };
    }

    private static String parent(PhysicalShardPlacement location, String child, String parent, String id, String owner,
            String prefix) {
        String detail = location.physicalTables().get(child);
        String header = location.physicalTables().get(parent);
        if (!ShardSwitchCheckProperties.Endpoint.identifier(detail)
                || !ShardSwitchCheckProperties.Endpoint.identifier(header)) {
            throw conflict("missing owner table in the approved placement");
        }
        String reference = prefix.isEmpty() ? "`" + detail + "`." : prefix;
        return "(SELECT p." + owner + " FROM `" + header + "` p WHERE p." + id + "=" + reference + id
                + (prefix.isEmpty() ? ")" : " FOR SHARE)");
    }
}
