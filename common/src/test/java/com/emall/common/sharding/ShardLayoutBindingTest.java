package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.mock.env.MockEnvironment;

class ShardLayoutBindingTest {
    @ParameterizedTest
    @ValueSource(strings = {"product", "inventory", "order", "payment"})
    void packagedRulesPreserveLogicalTableNamesAndRouteToTheConfiguredSlot(String service) throws IOException {
        var file = Path.of("..", service, "src", "main", "resources", "application.yml");
        var env = new MockEnvironment();
        env.getPropertySources()
                .addFirst(new MapPropertySource("deployment",
                        Map.of("EMALL_SHARDING_ENABLED", "true", "EMALL_DB_SHARD_COUNT", "2", "EMALL_TABLE_SHARD_COUNT",
                                "8", "EMALL_OUTBOX_TABLE_SHARD_COUNT", "8", "EMALL_VIRTUAL_SHARD_COUNT", "64")));
        new YamlPropertySourceLoader().load(service, new FileSystemResource(file))
                .forEach(env.getPropertySources()::addLast);
        var bound = Binder.get(env).bind("emall.sharding", ShardRoutingProperties.class).get();
        assertThat(bound.isEnabled()).isTrue();
        assertThat(bound.getVirtualShardCount()).isEqualTo(64);
        var target = new DefaultShardRoutingOperations(bound).decide("probe", 11);
        assertThat(target.databaseName()).isEqualTo("emall_" + service + "_01");
        assertThat(bound.getTables()).isNotEmpty();
        bound.getTables().forEach((table, rule) -> {
            assertThat(table).isEqualTo(rule.getTablePrefix());
            assertThat(rule.getTableShardCount()).isEqualTo(8);
            assertThat(target.physicalTables()).containsEntry(table, table + "_05");
        });
    }
}
