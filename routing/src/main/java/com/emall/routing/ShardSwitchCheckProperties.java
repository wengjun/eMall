package com.emall.routing;

import com.emall.common.sharding.PhysicalShardPlacement;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Getter
@Setter
@Component
@ConfigurationProperties("emall.routing.switch-check")
public class ShardSwitchCheckProperties {
    private int maxRows = 100_000;
    private int segmentRows = 2_048;
    private UUID sharedMigrationId;
    private List<Endpoint> endpoints = List.of();

    List<Endpoint> approved() {
        if (maxRows < 1 || maxRows > 1_000_000) {
            throw new IllegalStateException("switch verification row limit must be between 1 and 1000000");
        }
        if (segmentRows < 1 || segmentRows > 8_192) {
            throw new IllegalStateException("switch verification segment size must be between 1 and 8192");
        }
        var databases = new HashSet<String>();
        var servers = new HashSet<UUID>();
        for (var endpoint : endpoints) {
            endpoint.validate();
            if (!databases.add(endpoint.placement().databaseName()) || !servers.add(endpoint.serverUuid())) {
                throw new IllegalStateException("switch endpoints must identify distinct databases and servers");
            }
        }
        return List.copyOf(endpoints);
    }

    public record Endpoint(String namespace, Integer virtualShard, PhysicalShardPlacement placement, UUID serverUuid,
            String host, int port, String schema, String username, String password) {
        private void validate() {
            if (namespace == null || !namespace.matches("[a-z0-9-]{1,64}") || virtualShard == null || virtualShard < 0
                    || placement == null || serverUuid == null || host == null || !host.matches("[a-zA-Z0-9.-]{1,253}")
                    || port < 1 || port > 65535 || !identifier(schema) || username == null || username.isBlank()
                    || password == null || password.isBlank() || placement.physicalTables().isEmpty()
                    || !identifier(placement.databaseName())
                    || !placement.physicalTables().keySet().stream().allMatch(Endpoint::identifier)
                    || !placement.physicalTables().values().stream().allMatch(Endpoint::identifier)
                    || new HashSet<>(placement.physicalTables().values()).size() != placement.physicalTables().size()) {
                throw new IllegalStateException("invalid dedicated MySQL switch endpoint");
            }
        }

        static boolean identifier(String name) {
            return name != null && name.matches("[a-zA-Z0-9_]{1,64}");
        }

        Connection connect() throws SQLException {
            var options = new Properties();
            options.setProperty("user", username);
            options.setProperty("password", password);
            options.setProperty("connectTimeout", "2000");
            options.setProperty("socketTimeout", "5000");
            options.setProperty("tinyInt1isBit", "false");
            options.setProperty("connectionTimeZone", "+00:00");
            options.setProperty("forceConnectionTimeZoneToSession", "true");
            options.setProperty("sslMode", "127.0.0.1".equals(host) ? "REQUIRED" : "VERIFY_IDENTITY");
            return DriverManager.getConnection("jdbc:mysql://" + host + ":" + port + "/" + schema, options);
        }

        @Override
        public String toString() {
            return "Endpoint[namespace=" + namespace + ", virtualShard=" + virtualShard + ", serverUuid=" + serverUuid
                    + "]";
        }
    }
}
