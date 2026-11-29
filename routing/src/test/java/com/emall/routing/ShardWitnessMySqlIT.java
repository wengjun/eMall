package com.emall.routing;

import org.junit.jupiter.api.BeforeAll;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import com.emall.testsupport.DockerIntegrationSupport;
import org.junit.jupiter.api.condition.EnabledIf;

@EnabledIf(DockerIntegrationSupport.CONDITION)
@Testcontainers
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.flyway.enabled=true", "spring.cloud.nacos.discovery.enabled=false",
                "spring.cloud.nacos.config.enabled=false", "emall.security.auth.enabled=false",
                "emall.internal.operations-token=route-contract-token"})
class ShardWitnessMySqlIT extends ShardWitnessRecoveryContract {
    @Container
    static final MySQLContainer<?> DIRECTORY = new MySQLContainer<>("mysql:8.4");
    @Container
    static final MySQLContainer<?> WITNESS = new MySQLContainer<>("mysql:8.4");

    @DynamicPropertySource
    static void databases(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", DIRECTORY::getJdbcUrl);
        registry.add("spring.datasource.username", DIRECTORY::getUsername);
        registry.add("spring.datasource.password", DIRECTORY::getPassword);
        registry.add("emall.routing.witness.url", WITNESS::getJdbcUrl);
        registry.add("emall.routing.witness.username", WITNESS::getUsername);
        registry.add("emall.routing.witness.password", WITNESS::getPassword);
    }

    @BeforeAll
    static void initialize() {
        WitnessFixture.initialize(WITNESS.getJdbcUrl(), WITNESS.getUsername(), WITNESS.getPassword(), "lost", "rewound",
                "race");
    }

    @org.junit.jupiter.api.Test
    void attachmentCannotRewriteExistingHeadsOrNamespace() throws Exception {
        String ns = "least-privilege";
        String account = "'layout_attacher'@'%'";
        String db = "`" + WITNESS.getDatabaseName() + "`.";
        try (var root = java.sql.DriverManager.getConnection(WITNESS.getJdbcUrl(), "root", WITNESS.getPassword());
                var sql = root.createStatement()) {
            sql.execute("INSERT INTO shard_witness_namespace(namespace,virtual_shard_count)"
                    + " VALUES ('least-privilege',4096)");
            sql.execute("CREATE USER " + account + " IDENTIFIED BY 'test_attach_only'");
            sql.execute("GRANT SELECT ON " + db + "shard_witness_namespace TO " + account);
            sql.execute("GRANT SELECT ON " + db + "shard_witness_head TO " + account);
            sql.execute("GRANT SELECT,INSERT ON " + db + "shard_witness_layout TO " + account);
        }
        var witness = new VirtualShardVersionWitness(WITNESS.getJdbcUrl(), "layout_attacher", "test_attach_only",
                DIRECTORY.getJdbcUrl(), new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
        try {
            witness.enroll(ns, WitnessFixture.layout(), java.util.List.of(), true, "a".repeat(64));
            org.assertj.core.api.Assertions.assertThat(witness.verify(ns, 17, 4096, java.util.List.of()))
                    .isEqualTo(WitnessFixture.layout().fingerprint());
            try (var scoped =
                    java.sql.DriverManager.getConnection(WITNESS.getJdbcUrl(), "layout_attacher", "test_attach_only");
                    var sql = scoped.createStatement()) {
                org.assertj.core.api.Assertions.assertThatThrownBy(() -> sql.executeUpdate(
                        "UPDATE shard_witness_namespace SET virtual_shard_count=1 WHERE namespace='least-privilege'"))
                        .isInstanceOf(java.sql.SQLException.class);
                org.assertj.core.api.Assertions
                        .assertThatThrownBy(() -> sql.executeUpdate(
                                "UPDATE shard_witness_head SET mapping_version=1 WHERE namespace='least-privilege'"))
                        .isInstanceOf(java.sql.SQLException.class);
            }
        } finally {
            witness.close();
        }
    }
}
