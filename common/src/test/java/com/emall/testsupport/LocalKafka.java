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

/** A loopback-only KRaft node with isolated storage. */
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
        startCluster(List.of(this));
    }

    public static String startCluster(List<LocalKafka> nodes) throws Exception {
        int size = nodes.size();
        if (size != 1 && size != 3) {
            throw new IllegalArgumentException("Expected one or three brokers");
        }
        var sockets = new ArrayList<ServerSocket>();
        String clusterId = Uuid.randomUuid().toString();
        try {
            var voters = new ArrayList<String>();
            for (int i = 0; i < size; i++) {
                nodes.get(i).address = reserve(sockets);
                voters.add((i + 1) + "@" + reserve(sockets));
            }
            for (int i = 0; i < size; i++) {
                nodes.get(i).format(clusterId, voters, i);
            }
        } finally {
            for (var socket : sockets) {
                socket.close();
            }
        }
        var addresses = new ArrayList<String>();
        for (var node : nodes) {
            node.process = node.launch("broker.log", "kafka.Kafka", node.work.resolve("server.properties").toString());
            addresses.add(node.address);
        }
        String bootstrap = String.join(",", addresses);
        try (var admin = Admin.create(Map.of("bootstrap.servers", bootstrap, "default.api.timeout.ms", 45000))) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
            do {
                if (admin.describeCluster().nodes().get(50, TimeUnit.SECONDS).size() == size) {
                    return bootstrap;
                }
                Thread.sleep(200);
            } while (System.nanoTime() < deadline);
            throw new IOException("Expected " + size + " Kafka brokers");
        } catch (Exception failed) {
            for (var node : nodes) {
                failed.addSuppressed(new IOException(node.tail("broker.log")));
            }
            throw failed;
        }
    }

    private static String reserve(List<ServerSocket> sockets) throws IOException {
        var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
        sockets.add(socket);
        return "127.0.0.1:" + socket.getLocalPort();
    }

    private void format(String clusterId, List<String> voters, int index) throws Exception {
        Files.createDirectory(work);
        Path config = work.resolve("server.properties");
        String controller = voters.get(index).split("@")[1];
        Files.writeString(config, """
                process.roles=broker,controller
                node.id=%d
                controller.quorum.voters=%s
                listeners=PLAINTEXT://%s,CONTROLLER://%s
                advertised.listeners=PLAINTEXT://%s
                controller.listener.names=CONTROLLER
                listener.security.protocol.map=CONTROLLER:PLAINTEXT,PLAINTEXT:PLAINTEXT
                inter.broker.listener.name=PLAINTEXT
                log.dirs=data
                offsets.topic.replication.factor=%d
                offsets.topic.num.partitions=1
                min.insync.replicas=%d
                group.initial.rebalance.delay.ms=0
                num.partitions=1
                """.formatted(index + 1, String.join(",", voters), address, controller, address, voters.size(),
                voters.size() / 2 + 1));
        process = launch("format.log", "kafka.tools.StorageTool", "format", "-t", clusterId, "-c", config.toString());
        if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0) {
            throw new IOException("Kafka storage format failed: " + tail("format.log"));
        }
    }

    public void crash() throws Exception {
        if (process == null || !process.isAlive() || !process.destroyForcibly().waitFor(10, TimeUnit.SECONDS)) {
            throw new IOException("Could not crash the running test broker");
        }
    }

    private Process launch(String log, String... args) throws IOException {
        String binary = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", binary).toString(),
                "-Xms128m", "-Xmx384m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1",
                "-Dlog4j.configuration=" + home.resolve("config/log4j.properties").toUri(), "-Dkafka.logs.dir=" + work,
                "-cp", home.resolve("libs") + java.io.File.separator + "*"));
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
    public void close() throws InterruptedException, IOException {
        if (process != null && process.isAlive()) {
            process.destroy();
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(10, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Kafka process did not stop");
                }
            }
        }
        if (process != null) {
            ProcessFiles.awaitRelease(work);
        }
    }
}
