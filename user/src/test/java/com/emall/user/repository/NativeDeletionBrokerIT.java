package com.emall.user.repository;

import com.emall.testsupport.LocalKafka;
import com.emall.testsupport.MySqlContractDatabase;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@EnabledIf("nativeBackendSelected")
class NativeDeletionBrokerIT extends DeletionBrokerContract {
    @TempDir
    static Path work;
    @RegisterExtension
    static final MySqlContractDatabase MYSQL = new MySqlContractDatabase(() -> work, false);
    static LocalKafka kafka;

    static boolean nativeBackendSelected() {
        return !Boolean.getBoolean("emall.integration.require-docker")
                && !System.getProperty("emall.kafka.home", "").isBlank()
                && !System.getProperty("emall.mysql.home", "").isBlank();
    }

    @BeforeAll
    static void startBroker() throws Exception {
        kafka = new LocalKafka(Path.of(System.getProperty("emall.kafka.home")), work.resolve("broker"));
        kafka.start();
    }

    @AfterAll
    static void stopBroker() throws Exception {
        if (kafka != null) {
            kafka.close();
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url", () -> MYSQL.dataSource().getUrl());
        properties.add("spring.datasource.username", () -> MYSQL.dataSource().getUsername());
        properties.add("spring.datasource.password", () -> MYSQL.dataSource().getPassword());
        properties.add("spring.kafka.bootstrap-servers", () -> kafka.bootstrapServers());
    }

    @Override
    String bootstrapServers() {
        return kafka.bootstrapServers();
    }
}
