package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

class WitnessMaintenanceCommandIT {
    @Test
    void offlineCommandRegistersNamespaceAndExitsWithoutStartingAnHttpServer(@TempDir Path temp) throws Exception {
        String url = "jdbc:h2:file:" + temp.resolve("witness").toAbsolutePath() + ";MODE=MySQL";
        WitnessFixture.initialize(url, "sa", "");
        var file = temp.resolve("approved.json");
        Files.write(file,
                new com.fasterxml.jackson.databind.ObjectMapper()
                        .writeValueAsBytes(java.util.Map.of("namespace", "order", "virtualShardCount", 4096,
                                "baseLayout", WitnessFixture.layout(), "placements", java.util.List.of())));
        String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        var log = temp.resolve("command.log");
        var args = temp.resolve("classpath.args");
        String classpath = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Files.writeString(args, "-cp\n\"" + classpath.replace("\\", "/") + "\"\n");
        var command = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "@" + args,
                RoutingApplication.class.getName(), "enroll-witness", file.toString(), digest);
        command.environment().put("SPRING_DATASOURCE_URL", "jdbc:h2:mem:offline;MODE=MySQL");
        command.environment().put("SPRING_DATASOURCE_USERNAME", "sa");
        command.environment().put("EMALL_ROUTING_WITNESS_URL", url);
        command.environment().put("EMALL_ROUTING_WITNESS_USERNAME", "sa");
        Process child = command.redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertThat(child.waitFor(90, TimeUnit.SECONDS)).as("offline command exited").isTrue();
            assertThat(child.exitValue()).as(Files.readString(log)).isZero();
        } finally {
            if (child.isAlive()) {
                child.destroyForcibly();
            }
        }
        var jdbc = new JdbcTemplate(new DriverManagerDataSource(url, "sa", ""));
        assertThat(jdbc.queryForObject(
                "SELECT virtual_shard_count FROM shard_witness_namespace WHERE namespace='order'", Integer.class))
                .isEqualTo(4096);
        assertThat(jdbc.queryForObject("SELECT inventory_sha256 FROM shard_witness_layout WHERE namespace='order'"
                + " AND enrollment_kind='ENROLL' AND recorded_at IS NOT NULL", String.class)).isEqualTo(digest);
    }
}
