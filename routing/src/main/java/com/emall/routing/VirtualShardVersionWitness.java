package com.emall.routing;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.VirtualShardPlacement;
import com.emall.common.sharding.ShardBaseLayout;
import com.emall.common.sharding.PhysicalShardPlacement;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
final class VirtualShardVersionWitness {
    private static final java.util.regex.Pattern SHA256 = java.util.regex.Pattern.compile("[0-9a-f]{64}");
    private static final String HEAD = """
            SELECT n.virtual_shard_count, h.virtual_shard, h.mapping_version, h.placement_json, l.layout_sha256
              FROM shard_witness_namespace n JOIN shard_witness_layout l ON l.namespace=n.namespace
              LEFT JOIN shard_witness_head h
                ON h.namespace = n.namespace
            """;
    private final HikariDataSource pool;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final String writerPredicate;

    VirtualShardVersionWitness(@Value("${emall.routing.witness.url:}") String url,
            @Value("${emall.routing.witness.username:}") String username,
            @Value("${emall.routing.witness.password:}") String password,
            @Value("${spring.datasource.url:}") String directoryUrl, ObjectMapper json) {
        this.json = json;
        writerPredicate = url.startsWith("jdbc:h2:") ? "" : " AND NOT (@@GLOBAL.read_only OR @@GLOBAL.super_read_only)";
        if (url.isBlank()) {
            pool = null;
            jdbc = null;
            return;
        }
        HikariConfig config = new HikariConfig();
        requireIndependentEndpoint(url, directoryUrl);
        if (url.startsWith("jdbc:mysql:")) {
            config.addDataSourceProperty("connectTimeout", "1000");
            config.addDataSourceProperty("socketTimeout", "2000");
        }
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        config.setPoolName("routing-witness");
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(1000);
        config.setInitializationFailTimeout(-1);
        pool = new HikariDataSource(config);
        jdbc = new JdbcTemplate(pool);
        jdbc.setQueryTimeout(2);
    }

    static void requireIndependentEndpoint(String witness, String directory) {
        if (witness.equals(directory) || (witness.startsWith("jdbc:mysql:") && directory.startsWith("jdbc:mysql:")
                && mysqlEndpoint(witness).equalsIgnoreCase(mysqlEndpoint(directory)))) {
            throw new IllegalArgumentException("witness and directory must use independent database primaries");
        }
    }

    private static String mysqlEndpoint(String url) {
        var uri = java.net.URI.create(url.substring("jdbc:".length()));
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("expected a single MySQL primary endpoint");
        }
        return uri.getHost() + ":" + (uri.getPort() < 0 ? 3306 : uri.getPort());
    }

    String verify(String namespace, Integer shard, int shardCount, List<VirtualShardPlacement> placements) {
        requireConfigured();
        Map<Integer, VirtualShardPlacement> expected = new HashMap<>();
        placements.forEach(p -> expected.put(p.virtualShard(), p));
        String sql =
                HEAD + (shard == null ? "" : " AND h.virtual_shard = ?") + " WHERE n.namespace = ?" + writerPredicate;
        Object[] args = shard == null ? new Object[]{namespace} : new Object[]{shard, namespace};
        try {
            String fingerprint = jdbc.query(sql, rs -> {
                String digest = null;
                while (rs.next()) {
                    digest = rs.getString(5);
                    if (rs.getInt(1) != shardCount) {
                        return null;
                    }
                    int coordinate = rs.getInt(2);
                    if (!rs.wasNull()) {
                        var row = expected.remove(coordinate);
                        if (row == null || row.mappingVersion() != rs.getLong(3)
                                || !row.equals(decode(rs.getString(4)))) {
                            return null;
                        }
                    }
                }
                return expected.isEmpty() ? digest : null;
            }, args);
            if (fingerprint == null || !SHA256.matcher(fingerprint).matches()) {
                throw unavailable();
            }
            return fingerprint;
        } catch (DataAccessException ex) {
            throw unavailable(ex);
        }
    }

    // CAS before opening the directory transaction. A lost commit leaves the
    // coordinate fenced for repair.
    void advance(long previousVersion, VirtualShardPlacement next, VirtualShardMigrationEntity entity) {
        requireConfigured();
        try {
            var snapshot = json.writeValueAsString(next);
            var recovery = json.writeValueAsString(entity);
            int changed = previousVersion == 1
                    ? jdbc.update(
                            "INSERT INTO shard_witness_head"
                                    + "(namespace,virtual_shard,mapping_version,placement_json,recovery_json)"
                                    + " VALUES (?,?,?,?,?)",
                            next.namespace(), next.virtualShard(), next.mappingVersion(), snapshot, recovery)
                    : jdbc.update(
                            "UPDATE shard_witness_head SET mapping_version=?,placement_json=?,recovery_json=?"
                                    + " WHERE namespace=? AND virtual_shard=? AND mapping_version=?",
                            next.mappingVersion(), snapshot, recovery, next.namespace(), next.virtualShard(),
                            previousVersion);
            if (changed != 1) {
                throw unavailable();
            }
        } catch (JsonProcessingException | DataAccessException ex) {
            throw unavailable(ex);
        }
    }

    VirtualShardMigrationEntity recovery(String namespace, int shard, long version) {
        requireConfigured();
        try {
            var value = jdbc.queryForObject(
                    "SELECT recovery_json FROM shard_witness_head"
                            + " WHERE namespace=? AND virtual_shard=? AND mapping_version=?" + writerPredicate,
                    String.class, namespace, shard, version);
            return json.readValue(value, VirtualShardMigrationEntity.class);
        } catch (JsonProcessingException | DataAccessException ex) {
            throw unavailable(ex);
        }
    }

    private VirtualShardPlacement decode(String value) {
        try {
            return json.readValue(value, VirtualShardPlacement.class);
        } catch (JsonProcessingException ex) {
            throw unavailable(ex);
        }
    }

    record Entry(VirtualShardPlacement placement, VirtualShardMigrationEntity record) {
    }

    PhysicalShardPlacement baseline(String namespace, int shard) {
        return layout(namespace).placement(shard);
    }

    ShardBaseLayout layout(String namespace) {
        requireConfigured();
        try {
            return jdbc.queryForObject(
                    "SELECT layout_json,layout_sha256 FROM shard_witness_layout WHERE namespace=?" + writerPredicate,
                    (row, index) -> {
                        try {
                            var layout = json.readValue(row.getString(1), ShardBaseLayout.class);
                            if (!layout.fingerprint().equals(row.getString(2))) {
                                throw unavailable();
                            }
                            return layout;
                        } catch (JsonProcessingException e) {
                            throw unavailable(e);
                        }
                    }, namespace);
        } catch (DataAccessException e) {
            throw unavailable(e);
        }
    }

    void enroll(String namespace, ShardBaseLayout layout, List<Entry> approved, boolean attach, String inventorySha256)
            throws JsonProcessingException {
        requireConfigured();
        String digest = layout.fingerprint();
        String definition = json.writeValueAsString(layout);
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(pool));
        if (attach) {
            // InnoDB protects reads in an explicit serializable transaction without
            // granting UPDATE on the heads.
            tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_SERIALIZABLE);
        }
        tx.executeWithoutResult(status -> {
            // An existing namespace is never reset, even when the supplied inventory is
            // empty.
            if (attach) {
                Integer count =
                        jdbc.queryForObject("SELECT virtual_shard_count FROM shard_witness_namespace WHERE namespace=?",
                                Integer.class, namespace);
                if (!java.util.Objects.equals(count, layout.virtualShardCount())) {
                    throw unavailable();
                }
            } else {
                jdbc.update("INSERT INTO shard_witness_namespace(namespace,virtual_shard_count) VALUES (?,?)",
                        namespace, layout.virtualShardCount());
                for (var entry : approved) {
                    advance(1, entry.placement(), entry.record());
                }
            }
            jdbc.update(
                    "INSERT INTO shard_witness_layout(namespace,layout_sha256,layout_json,inventory_sha256,"
                            + "enrollment_kind) VALUES (?,?,?,?,?)",
                    namespace, digest, definition, inventorySha256, attach ? "ATTACH" : "ENROLL");
            // Existing heads are compared, never regenerated or replaced during an upgrade.
            verify(namespace, null, layout.virtualShardCount(), approved.stream().map(Entry::placement).toList());
            if (attach) {
                for (var entry : approved) {
                    var head = entry.placement();
                    var saved = recovery(namespace, head.virtualShard(), head.mappingVersion());
                    if (!json.valueToTree(saved).equals(json.valueToTree(entry.record()))) {
                        throw unavailable();
                    }
                }
            }
        });
    }

    private void requireConfigured() {
        if (jdbc == null) {
            throw unavailable();
        }
    }

    private BusinessException unavailable() {
        return new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                "shard directory does not have a verified witness");
    }

    private BusinessException unavailable(Exception cause) {
        var failure = unavailable();
        failure.initCause(cause);
        return failure;
    }

    @PreDestroy
    void close() {
        if (pool != null) {
            pool.close();
        }
    }
}
