package com.emall.testsupport;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.common.Uuid;

/** Starts a single loopback-only KRaft node in a fresh test directory. */
public final class LocalKafka implements AutoCloseable {
    private final Path home;
    private final Path work;
    private Process process;
    private String address;

    public LocalKafka(Path home, Path work) {
        this.home = home.toAbsolutePath();
        this.work = work.toAbsolutePath();
    }

    public void start() throws Exception {
        Files.createDirectory(work);
        Path config = work.resolve("server.properties");
        try (var client = port(); var controller = port()) {
            address = "127.0.0.1:" + client.getLocalPort();
            String quorum = "127.0.0.1:" + controller.getLocalPort();
            Files.writeString(config, """
                    process.roles=broker,controller
                    node.id=1
                    controller.quorum.voters=1@%s
                    listeners=PLAINTEXT://%s,CONTROLLER://%s
                    advertised.listeners=PLAINTEXT://%s
                    controller.listener.names=CONTROLLER
                    listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
                    inter.broker.listener.name=PLAINTEXT
                    log.dirs=data
                    offsets.topic.replication.factor=1
                    offsets.topic.num.partitions=1
                    group.initial.rebalance.delay.ms=0
                    num.partitions=1
                    """.formatted(quorum, address, quorum, address));
        }
        try {
            process = launch("format.log", "kafka.tools.StorageTool", "format", "-t", Uuid.randomUuid().toString(),
                    "-c", config.toString());
            if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IOException("Kafka storage format failed: " + tail("format.log"));
            }
            process = launch("broker.log", "kafka.Kafka", config.toString());
            try (var admin = Admin.create(Map.of("bootstrap.servers", address, "default.api.timeout.ms", 45000))) {
                if (admin.describeCluster().nodes().get(50, TimeUnit.SECONDS).size() != 1) {
                    throw new IOException("Expected one Kafka broker");
                }
            }
        } catch (Exception failed) {
            close();
            throw new IOException("Kafka startup failed: " + tail("broker.log"), failed);
        }
    }

    private ServerSocket port() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    }

    private Process launch(String log, String... args) throws IOException {
        String binary = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                "-Xms128m", "-Xmx384m", "-Dlog4j.configuration=" + home.resolve("config/log4j.properties").toUri(),
                "-Dkafka.logs.dir=" + work, "-cp", home.resolve("libs") + java.io.File.separator + "*"));
        command.addAll(List.of(args));
        return new ProcessBuilder(command).directory(work.toFile()).redirectErrorStream(true)
                .redirectOutput(work.resolve(log).toFile()).start();
    }

    private String tail(String name) throws IOException {
        Path log = work.resolve(name);
        if (!Files.exists(log)) {
            return "(no " + name + ")";
        }
        String contents = Files.readString(log);
        return contents.substring(Math.max(0, contents.length() - 2000));
    }

    public String bootstrapServers() {
        return address;
    }

    @Override
    public void close() throws InterruptedException {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Kafka process did not stop");
                }
            }
        }
    }
}
