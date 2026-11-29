package com.emall.testsupport;

import java.nio.file.Path;
import org.testcontainers.kafka.ConfluentKafkaContainer;

/**
 * Runs a contract against a fresh broker, never an externally configured
 * cluster.
 */
public final class KafkaContractBroker {
    public static final String CONDITION = "com.emall.testsupport.KafkaContractBroker#available";

    private KafkaContractBroker() {
    }

    public static boolean available() {
        return nativeSelected() || DockerIntegrationSupport.isDockerAvailable();
    }

    public static void run(Path directory, Contract contract) throws Exception {
        if (nativeSelected()) {
            try (var broker = new LocalKafka(Path.of(System.getProperty("emall.kafka.home")), directory)) {
                broker.start();
                contract.verify(broker.bootstrapServers());
            }
        } else {
            try (var broker = new ConfluentKafkaContainer("confluentinc/cp-kafka:7.7.1")) {
                broker.start();
                contract.verify(broker.getBootstrapServers());
            }
        }
    }

    private static boolean nativeSelected() {
        return !Boolean.getBoolean("emall.integration.require-docker")
                && !System.getProperty("emall.kafka.home", "").isBlank();
    }

    @FunctionalInterface
    public interface Contract {
        void verify(String bootstrap) throws Exception;
    }
}
