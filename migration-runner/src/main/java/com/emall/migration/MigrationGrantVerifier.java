package com.emall.migration;

import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Pattern;

final class MigrationGrantVerifier {
    private static final Set<String> REQUIRED =
            Set.of("SELECT", "INSERT", "UPDATE", "DELETE", "CREATE", "ALTER", "INDEX");
    private static final Set<String> OPTIONAL = Set.of("DROP", "CREATE TEMPORARY TABLES", "REFERENCES", "LOCK TABLES");
    private static final Pattern DIRECT =
            Pattern.compile("GRANT ([A-Z, ]+) ON `([a-z0-9_\\\\]+)`\\.\\* TO `(?:``|[^`])+`@`(?:``|[^`])+`");

    private MigrationGrantVerifier() {
    }

    static void verify(MigrationTarget target, int shardCount) {
        if (target.dryRun()) {
            return;
        }
        var options = new Properties();
        options.setProperty("user", target.username());
        options.setProperty("password", target.password());
        options.setProperty("connectTimeout", "5000");
        options.setProperty("socketTimeout", "10000");
        try (var connection = DriverManager.getConnection(target.jdbcUrl(), options);
                var sql = connection.createStatement()) {
            boolean literal;
            try (var identity = sql.executeQuery("SELECT DATABASE(), CURRENT_ROLE(), @@GLOBAL.partial_revokes")) {
                if (!identity.next() || !target.database().equals(identity.getString(1))
                        || !"NONE".equals(identity.getString(2))) {
                    throw new IllegalStateException("migration requires the planned database and direct grants");
                }
                literal = identity.getBoolean(3);
            }
            try (var grants = sql.executeQuery("SHOW GRANTS")) {
                var rows = new ArrayList<String>();
                while (grants.next()) {
                    rows.add(grants.getString(1));
                }
                var privileges = validate(target.service(), target.database(), shardCount, literal, rows);
                if (target.inventoryV9WritersDrained() && !privileges.contains("CREATE TEMPORARY TABLES")) {
                    throw new IllegalStateException("missing temporary table privilege for " + target.database());
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("migration grant preflight failed for " + target.database(), ex);
        }
    }

    static Set<String> validate(String service, String database, int shardCount, boolean literal, List<String> grants) {
        var granted = new HashSet<String>();
        for (String grant : grants) {
            if (grant.startsWith("GRANT USAGE ON *.* TO ") && !grant.contains(" WITH GRANT OPTION")) {
                continue;
            }
            var direct = DIRECT.matcher(grant);
            if (!direct.matches()) {
                throw new IllegalStateException("migration requires direct database grants without delegation");
            }
            String raw = direct.group(2);
            String schema = raw.replace("\\_", "_");
            // Unless partial_revokes is enabled, even quoted underscores match any
            // character.
            if (!raw.equals(literal ? schema : schema.replace("_", "\\_")) || !owns(service, schema, shardCount)) {
                throw new IllegalStateException("migration grant outside the service topology for " + service);
            }
            for (String privilege : direct.group(1).split(", ")) {
                if (!REQUIRED.contains(privilege) && !OPTIONAL.contains(privilege)) {
                    throw new IllegalStateException("unexpected migration privilege for " + service);
                }
                if (schema.equals(database)) {
                    granted.add(privilege);
                }
            }
        }
        if (!granted.containsAll(REQUIRED)) {
            throw new IllegalStateException("missing migration privileges for " + database);
        }
        return granted;
    }

    private static boolean owns(String service, String schema, int shardCount) {
        String prefix = "emall_" + service;
        if (shardCount == 1) {
            return schema.equals(prefix);
        }
        if (!schema.startsWith(prefix + "_")) {
            return false;
        }
        String suffix = schema.substring(prefix.length() + 1);
        if (!suffix.matches("[0-9]{2,9}")) {
            return false;
        }
        int shard = Integer.parseInt(suffix);
        return shard < shardCount && suffix.equals("%02d".formatted(shard));
    }
}
