package com.emall.migration;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

@Getter
@Setter
@ConfigurationProperties("emall.migration")
public class MigrationRunnerProperties {
    public static final List<String> SUPPORTED_SERVICES =
            List.of("identity", "inventory", "order", "payment", "product", "risk", "routing", "user");

    private String service = "";
    private String region = "default";
    private List<Integer> shards = new ArrayList<>(List.of(0));
    private int databaseShardCount;
    private String jdbcUrlTemplate = "";
    private String username = "";
    private String password = "";
    private List<String> locations = new ArrayList<>(List.of("filesystem:/app/migrations"));
    private String historyTable = "flyway_schema_history";
    private String operator = "unknown";
    private String batchId = "unknown";
    private boolean baselineOnMigrate;
    private boolean dryRun;
    private boolean createPhysicalTables;
    private int defaultTableShardCount = 64;
    private int outboxTableShardCount = 64;
    private String cellId = "cell-a";
    private int canaryShardCount = 1;
    private int batchSize = 4;
    private int maxParallelism = 2;
    private Duration batchTimeout = Duration.ofMinutes(15);
    private Duration pauseBetweenBatches = Duration.ZERO;
    private MigrationPhase phase = MigrationPhase.EXPAND;
    private boolean allowDestructiveChanges;
    private String minimumCompatibleVersion = "";
    private String approvalReference = "";
    private boolean inventoryV9WritersDrained;

    public List<MigrationTarget> expandTargets() {
        String normalizedService = normalizeService();
        if (inventoryV9WritersDrained && (!normalizedService.equals("inventory") || !createPhysicalTables
                || defaultTableShardCount < 2 || !StringUtils.hasText(approvalReference))) {
            throw new IllegalStateException(
                    "offline V9 conversion requires inventory physical tables and an approval reference");
        }
        List<Integer> normalizedShards = normalizeShards();
        List<MigrationTarget> targets = new ArrayList<>(normalizedShards.size());
        for (Integer shard : normalizedShards) {
            targets.add(target(normalizedService, shard));
        }
        return List.copyOf(targets);
    }

    public List<List<MigrationTarget>> planBatches() {
        return MigrationBatchPlanner.plan(expandTargets(), canaryShardCount, batchSize);
    }

    private MigrationTarget target(String normalizedService, int shard) {
        String shardText = "%02d".formatted(shard);
        String databasePrefix = "emall_%s".formatted(normalizedService.replace('-', '_'));
        String database = databaseShardCount > 1 ? databasePrefix + '_' + shardText : databasePrefix;
        String jdbcUrl = replaceTokens(jdbcUrlTemplate, normalizedService, shardText, database);
        validateDatabaseScope(jdbcUrl, database);
        if (!dryRun && (!StringUtils.hasText(username) || !StringUtils.hasText(password))) {
            throw new IllegalStateException("service-scoped migration username and password must be configured");
        }
        List<String> resolvedLocations = locations == null
                ? List.of()
                : locations.stream().map(String::trim).filter(StringUtils::hasText).toList();
        if (resolvedLocations.isEmpty()) {
            throw new IllegalStateException("emall.migration.locations must contain the service migration artifact");
        }
        return new MigrationTarget(normalizedService, region.trim(), shard, database, jdbcUrl, username, password,
                resolvedLocations, historyTable, operator, batchId, baselineOnMigrate, dryRun, createPhysicalTables,
                defaultPhysicalTables(normalizedService), phase, allowDestructiveChanges, minimumCompatibleVersion,
                approvalReference, inventoryV9WritersDrained);
    }

    private String normalizeService() {
        String normalized = service == null ? "" : service.trim();
        if (!SUPPORTED_SERVICES.contains(normalized)) {
            throw new IllegalStateException(
                    "emall.migration.service must identify one supported service: " + normalized);
        }
        if (!StringUtils.hasText(region)) {
            throw new IllegalStateException("emall.migration.region must be configured");
        }
        if (!StringUtils.hasText(jdbcUrlTemplate)) {
            throw new IllegalStateException("emall.migration.jdbc-url-template must be configured");
        }
        return normalized;
    }

    private List<Integer> normalizeShards() {
        if (databaseShardCount <= 0) {
            throw new IllegalStateException("emall.migration.database-shard-count must specify the physical topology");
        }
        if (shards == null || shards.isEmpty()) {
            throw new IllegalStateException("emall.migration.shards must contain at least one shard");
        }
        if (shards.stream().anyMatch(shard -> shard == null || shard < 0 || shard >= databaseShardCount)) {
            throw new IllegalStateException("emall.migration.shards contains an index outside the physical topology");
        }
        List<Integer> normalized = shards.stream().distinct().sorted().toList();
        if (normalized.size() != shards.size()) {
            throw new IllegalStateException("emall.migration.shards must not contain duplicate indexes");
        }
        if (canaryShardCount <= 0 || canaryShardCount > normalized.size()) {
            throw new IllegalStateException(
                    "emall.migration.canary-shard-count must be between one and the shard count");
        }
        if (batchSize <= 0 || maxParallelism <= 0) {
            throw new IllegalStateException("migration batch size and parallelism must be positive");
        }
        if (batchTimeout == null || batchTimeout.isZero() || batchTimeout.isNegative()) {
            throw new IllegalStateException("emall.migration.batch-timeout must be positive");
        }
        if (pauseBetweenBatches == null || pauseBetweenBatches.isNegative()) {
            throw new IllegalStateException("emall.migration.pause-between-batches cannot be negative");
        }
        return normalized;
    }

    private void validateDatabaseScope(String jdbcUrl, String expectedDatabase) {
        if (jdbcUrl.toLowerCase().contains("createdatabaseifnotexist=true")) {
            throw new IllegalStateException("migration jobs cannot create databases");
        }
        int scheme = jdbcUrl.indexOf("://");
        int pathStart = scheme < 0 ? -1 : jdbcUrl.indexOf('/', scheme + 3);
        int queryStart = pathStart < 0 ? -1 : jdbcUrl.indexOf('?', pathStart + 1);
        String database =
                pathStart < 0 ? "" : jdbcUrl.substring(pathStart + 1, queryStart < 0 ? jdbcUrl.length() : queryStart);
        if (!database.equals(expectedDatabase)) {
            throw new IllegalStateException("migration JDBC URL must target the planned database: " + expectedDatabase);
        }
    }

    private List<PhysicalTableRule> defaultPhysicalTables(String normalizedService) {
        return switch (normalizedService) {
            case "order" -> List.of(rule("order_record"), rule("outbox_event"), rule("order_create_saga"),
                    rule("order_payment_confirmation"));
            case "payment" -> List.of(rule("payment_order"), rule("payment_ledger_entry"),
                    rule("payment_channel_statement"), rule("payment_reconciliation_record"));
            case "inventory" ->
                List.of(rule("inventory_item"), rule("inventory_bucket"), rule("inventory_reservation"));
            case "product" -> List.of(rule("product"), rule("outbox_event"));
            case "user" -> List.of(rule("user_account"));
            default -> List.of();
        };
    }

    private PhysicalTableRule rule(String table) {
        int count = table.equals("outbox_event") ? outboxTableShardCount : defaultTableShardCount;
        return new PhysicalTableRule(table, table, count, cellId);
    }

    private String replaceTokens(String value, String normalizedService, String shard, String database) {
        return value.replace("{service}", normalizedService).replace("{region}", region.trim())
                .replace("{shard}", shard).replace("{database}", database);
    }

}
