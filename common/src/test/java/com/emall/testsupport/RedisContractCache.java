package com.emall.testsupport;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ConditionEvaluationResult;
import org.junit.jupiter.api.extension.ExecutionCondition;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;

public final class RedisContractCache implements ExecutionCondition, BeforeAllCallback, AfterAllCallback {
    private final Supplier<Path> work;
    private final String executable = System.getProperty("emall.redis.executable", "");
    private final String password = UUID.randomUUID().toString();
    private String replicationAlias;
    private final MySqlContractDatabase.Backend backend;
    private String host;
    private int port;
    private AutoCloseable running;

    public RedisContractCache(Supplier<Path> work) {
        this.work = work;
        backend = MySqlContractDatabase.select(Boolean.getBoolean("emall.integration.require-docker"), executable,
                () -> DockerClientFactory.instance().isDockerAvailable());
    }

    @Override
    public ConditionEvaluationResult evaluateExecutionCondition(ExtensionContext context) {
        return backend == MySqlContractDatabase.Backend.UNAVAILABLE
                ? ConditionEvaluationResult.disabled("No Docker or isolated Redis executable")
                : ConditionEvaluationResult.enabled("Redis contract backend: " + backend);
    }

    public RedisContractCache onReplicationNetwork() {
        replicationAlias = "cache-" + UUID.randomUUID();
        return this;
    }

    public String replicationHost() {
        return backend == MySqlContractDatabase.Backend.NATIVE ? host : replicationAlias;
    }

    public int replicationPort() {
        return backend == MySqlContractDatabase.Backend.NATIVE ? port : 6379;
    }

    @Override
    public void beforeAll(ExtensionContext context) throws Exception {
        try {
            if (backend == MySqlContractDatabase.Backend.NATIVE) {
                startLocal();
            } else {
                var redis = new GenericContainer<>("redis:7.2-alpine").withExposedPorts(6379)
                        .withCommand("redis-server", "--requirepass", password);
                if (replicationAlias != null) {
                    redis.withNetwork(Network.SHARED).withNetworkAliases(replicationAlias);
                }
                running = redis;
                redis.start();
                host = redis.getHost();
                port = redis.getFirstMappedPort();
            }
        } catch (Exception failure) {
            try {
                close();
            } catch (Exception cleanup) {
                failure.addSuppressed(cleanup);
            }
            throw failure;
        }
    }

    private void startLocal() throws Exception {
        Path directory = work.get();
        Path config = directory.resolve("redis.conf");
        host = "127.0.0.1";
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(host))) {
            port = socket.getLocalPort();
        }
        Files.writeString(config, """
                bind 127.0.0.1
                protected-mode yes
                port %d
                requirepass %s
                save ""
                appendonly no
                maxmemory 64mb
                """.formatted(port, password));
        var log = directory.resolve("redis.log");
        var process =
                new ProcessBuilder(Path.of(executable).toAbsolutePath().toString(), config.toAbsolutePath().toString())
                        .directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        running = () -> {
            process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                throw new IOException("Isolated Redis did not stop");
            }
            ProcessFiles.awaitRelease(log);
        };
        long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
        while (process.isAlive() && System.nanoTime() < deadline) {
            try (var client = new Socket()) {
                client.connect(new InetSocketAddress(host, port), 500);
                client.setSoTimeout(500);
                client.getOutputStream()
                        .write(("AUTH " + password + "\r\nPING\r\n").getBytes(StandardCharsets.US_ASCII));
                var reply =
                        new BufferedReader(new InputStreamReader(client.getInputStream(), StandardCharsets.US_ASCII));
                if ("+OK".equals(reply.readLine()) && "+PONG".equals(reply.readLine())) {
                    return;
                }
            } catch (IOException ignored) {
                // The listener is not ready yet.
            }
            Thread.sleep(100);
        }
        throw new IOException(
                "Isolated Redis did not become ready: " + Files.readString(log).replace(password, "[redacted]"));
    }

    public LettuceConnectionFactory openConnectionFactory() {
        var config = new RedisStandaloneConfiguration(host, port);
        config.setPassword(password);
        var factory = new LettuceConnectionFactory(config);
        factory.afterPropertiesSet();
        return factory;
    }

    public String host() {
        return host;
    }

    public int port() {
        return port;
    }

    public String password() {
        return password;
    }

    @Override
    public void afterAll(ExtensionContext context) throws Exception {
        close();
    }

    private void close() throws Exception {
        var active = running;
        running = null;
        if (active != null) {
            active.close();
        }
    }
}
