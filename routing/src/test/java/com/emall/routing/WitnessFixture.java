package com.emall.routing;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

final class WitnessFixture {
    static com.emall.common.sharding.ShardRoutingProperties properties() {
        var props = new com.emall.common.sharding.ShardRoutingProperties();
        props.setEnabled(true);
        props.setDatabasePrefix("emall_order");
        props.setVirtualShardCount(4096);
        props.setTables(java.util.Map.of("orders",
                new com.emall.common.sharding.ShardRoutingProperties.TableRule("orders", 64)));
        return props;
    }

    static com.emall.common.sharding.ShardBaseLayout layout() {
        return com.emall.common.sharding.ShardBaseLayout.capture(properties());
    }

    static void initialize(String url, String user, String password, String... namespaces) {
        initialize(url, user, password, layout(), namespaces);
    }

    static void initialize(String url, String user, String password, com.emall.common.sharding.ShardBaseLayout layout,
            String... namespaces) {
        var db = new DriverManagerDataSource(url, user, password);
        new ResourceDatabasePopulator(new ClassPathResource("shard-witness-schema.sql")).execute(db);
        var jdbc = new JdbcTemplate(db);
        String definition;
        try {
            definition = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(layout);
        } catch (com.fasterxml.jackson.core.JsonProcessingException ex) {
            throw new IllegalStateException(ex);
        }
        for (String ns : namespaces) {
            jdbc.update("INSERT INTO shard_witness_namespace VALUES (?,?)", ns, layout.virtualShardCount());
            jdbc.update(
                    "INSERT INTO shard_witness_layout(namespace,layout_sha256,layout_json,inventory_sha256,"
                            + "enrollment_kind) VALUES (?,?,?,?,?)",
                    ns, layout.fingerprint(), definition, "0".repeat(64), "ENROLL");
        }
    }
}
