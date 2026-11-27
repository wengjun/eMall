package com.emall.chaos;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

class DockerComposeTopologyIT {
    @Test
    void onlyGatewayPublishesAPortAndAppsUseCoreArtifacts() throws IOException {
        Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
        Map<String, Object> compose = yaml.load(Files.readString(Path.of("..", "compose.yml")));
        @SuppressWarnings("unchecked")
        var services = (Map<String, Map<String, Object>>) compose.get("services");
        assertThat(services.keySet()).containsExactlyInAnyOrder("gateway", "product", "inventory", "order", "payment",
                "mysql", "redis", "kafka");
        for (var entry : services.entrySet()) {
            var spec = entry.getValue();
            if ("gateway".equals(entry.getKey())) {
                assertThat(spec.get("ports")).isEqualTo(java.util.List.of("127.0.0.1:8080:8080"));
            } else {
                assertThat(spec).doesNotContainKey("ports");
            }
            if (spec.get("build") instanceof Map<?, ?> build) {
                assertThat(build.get("args")).isEqualTo(Map.of("MODULE", entry.getKey()));
                assertThat(((Map<?, ?>) spec.get("environment")).get("SPRING_PROFILES_ACTIVE")).isEqualTo("trade-core");
                assertThat(Path.of("..", entry.getKey(), "pom.xml")).isRegularFile();
            }
        }
    }
}
