package com.emall.routing;

import static com.emall.routing.MySqlShardSwitchVerifier.conflict;

import com.emall.common.sharding.PhysicalShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.ShardWriteFencedException;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.routing.ShardSliceAudit.Row;
import com.emall.routing.ShardSwitchCheckProperties.Endpoint;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;

final class ShardFenceTriggers {
    record Trigger(String name, String table, String event, String body) {
        String create() {
            return "CREATE TRIGGER `" + name + "` AFTER " + event + " ON `" + table + "` FOR EACH ROW " + body;
        }
    }

    private ShardFenceTriggers() {
    }

    static List<Trigger> build(VirtualShardPlacement placement, PhysicalShardPlacement location, ShardBaseLayout layout,
            String binding, boolean target) {
        var triggers = new ArrayList<Trigger>();
        String permit = target ? "state='CAPTURING' AND baseline_ready=1" : "state='CAPTURING'";
        String capture = """
                INSERT INTO emall_shard_delta (migration_id,owner_id,revision)
                    VALUES ('%s',CAST(owner_key AS UNSIGNED),1)
                    ON DUPLICATE KEY UPDATE revision=revision+1;""".formatted(placement.migrationId());
        var prefix = "sf_" + placement.migrationId().replace("-", "") + "_";
        for (var entry : new TreeMap<>(location.physicalTables()).entrySet()) {
            String table = entry.getValue();
            if (!Endpoint.identifier(table) || table.startsWith("emall_shard_")) {
                throw conflict("invalid routed table name");
            }
            String logical = entry.getKey();
            String oldOwner = ShardSliceAudit.ownerExpression(placement, location, logical, Row.OLD);
            String newOwner = ShardSliceAudit.ownerExpression(placement, location, logical, Row.NEW);
            for (String event : List.of("INSERT", "UPDATE", "DELETE")) {
                String owner = event.equals("DELETE") ? oldOwner : newOwner;
                String immutable = event.equals("UPDATE") ? """
                        IF NOT (CAST(%s AS BINARY) <=> CAST(owner_key AS BINARY)) THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Cannot change shard owner during migration';
                        END IF;
                        """.formatted(oldOwner) : "";
                String body = """
                        BEGIN
                            DECLARE owner_key TEXT;
                            DECLARE h BIGINT UNSIGNED;
                            DECLARE write_mode TINYINT;
                            SET owner_key = CAST(%s AS CHAR);
                            IF owner_key IS NULL OR owner_key NOT REGEXP '^[1-9][0-9]{0,18}$'
                                OR CAST(owner_key AS DECIMAL(20,0)) > 9223372036854775807 THEN
                                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Invalid shard owner';
                            END IF;
                            SET h = CAST(owner_key AS UNSIGNED);
                            IF CAST(owner_key AS BINARY) <> CAST(CAST(h AS CHAR) AS BINARY) THEN
                                SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Noncanonical shard owner';
                            END IF;
                            %s%s%s
                            IF MOD(h, %d) = %d THEN
                                SET write_mode = (SELECT CASE
                                    WHEN %s THEN 1
                                    WHEN state='FROZEN'
                                        AND IS_USED_LOCK('emall-shard-fence-maintenance')=CONNECTION_ID()
                                        AND EXISTS (SELECT 1 FROM emall_shard_import
                                            WHERE writer_connection=CONNECTION_ID()
                                            AND migration_id='%s') THEN 2
                                    ELSE 0 END FROM emall_shard_fence
                                    WHERE %s AND server_uuid=@@GLOBAL.server_uuid FOR SHARE);
                                IF COALESCE(write_mode,0)=0 THEN
                                    SIGNAL SQLSTATE '45000' SET MYSQL_ERRNO=%d,
                                        MESSAGE_TEXT='Shard writes are fenced';
                                ELSEIF write_mode=1 THEN
                                    %s
                                END IF;
                            END IF;
                        END""".formatted(owner, immutable, parentGuard(placement, logical, event), hash(layout),
                        layout.virtualShardCount(), placement.virtualShard(), permit, placement.migrationId(), binding,
                        ShardWriteFencedException.MYSQL_ERROR, capture);
                triggers.add(new Trigger(prefix + triggers.size(), table, event, body));
            }
        }
        return List.copyOf(triggers);
    }

    // A child cannot be reclassified by deleting or renumbering its owner row.
    private static String parentGuard(VirtualShardPlacement migration, String logical, String event) {
        if (event.equals("INSERT")) {
            return "";
        }
        String reference = referenceGuard(logical, event.equals("UPDATE"));
        if (!reference.isEmpty()) {
            return reference;
        }
        var children = switch (logical) {
            case "order_record" -> List.of("order_payment_confirmation");
            case "payment_order" -> List.of("payment_channel_statement", "payment_reconciliation_record");
            default -> List.<String>of();
        };
        String id = logical.equals("order_record") ? "order_id" : "payment_id";
        var checks = new StringBuilder();
        for (String child : children) {
            String table = migration.primary().physicalTables().get(child);
            if (table != null) {
                String change = event.equals("UPDATE") ? "NOT (OLD." + id + " <=> NEW." + id + ") AND " : "";
                checks.append("""
                        IF %sEXISTS (SELECT 1 FROM `%s` c WHERE c.%s=OLD.%s FOR SHARE) THEN
                            SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Cannot orphan a routed row';
                        END IF;
                        """.formatted(change, table, id, id));
            }
        }
        return checks.toString();
    }

    private static String referenceGuard(String table, boolean update) {
        String changed;
        String exists;
        switch (table) {
            case "inventory_stock_ledger" -> {
                changed = "NOT (OLD.request_id <=> NEW.request_id) OR NOT (OLD.operation <=> NEW.operation)";
                exists = "OLD.operation='STOCK_RESERVED' AND " + sequence("InventoryReservation:", "request_id");
            }
            case "order_route_index" -> {
                changed = "NOT (OLD.order_id <=> NEW.order_id)";
                exists = sequence("Order:", "order_id");
            }
            case "payment_route_index" -> {
                changed = "NOT (OLD.payment_id <=> NEW.payment_id)";
                exists = sequence("Payment:", "payment_id") + """
                         OR EXISTS (SELECT 1 FROM payment_refund_order
                                    WHERE payment_id=OLD.payment_id FOR SHARE)
                         OR EXISTS (SELECT 1 FROM payment_channel_statement_archive
                                    WHERE payment_id=OLD.payment_id FOR SHARE)
                         OR EXISTS (SELECT 1 FROM payment_reconciliation_record_archive
                                    WHERE payment_id=OLD.payment_id FOR SHARE)
                         OR EXISTS (SELECT 1 FROM idempotency_record_archive
                                    WHERE business_type IN ('PaymentRefund','PaymentCallback')
                                    AND business_id=CAST(OLD.payment_id AS CHAR) FOR SHARE)
                         OR EXISTS (SELECT 1 FROM idempotency_record
                                    WHERE business_type IN ('PaymentRefund','PaymentCallback')
                                    AND business_id=CAST(OLD.payment_id AS CHAR) FOR SHARE)
                        """;
            }
            default -> {
                return "";
            }
        }
        return """
                IF %s(%s) THEN
                    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='Cannot orphan an auxiliary row';
                END IF;
                """.formatted(update ? "(" + changed + ") AND " : "", exists);
    }

    private static String sequence(String type, String id) {
        return "EXISTS (SELECT 1 FROM outbox_aggregate_sequence WHERE aggregate_key=CONCAT('" + type + "',OLD." + id
                + ") FOR SHARE)";
    }

    private static String hash(ShardBaseLayout layout) {
        // Preserve Java long overflow before each logical shift. The shard count is a
        // power of two.
        return switch (layout.keyHash()) {
            case MODULO_V1 -> "";
            case MIX64_V2 -> """
                    SET h = MOD(CAST((h ^ (h >> 30)) AS DECIMAL(20,0)) * 13787848793156543929,18446744073709551616);
                    SET h = MOD(CAST((h ^ (h >> 27)) AS DECIMAL(20,0)) * 10723151780598845931,18446744073709551616);
                    SET h = h ^ (h >> 31);
                    """;
        };
    }
}
