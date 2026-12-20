package com.emall.testsupport;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * A child JVM running the actual service artifact against fixture-owned
 * endpoints.
 */
public class PackagedTradeService implements AutoCloseable {
    private final Path log;
    private final Process process;
    private final String address;

    public PackagedTradeService(Path jar, String name, Path work, DriverManagerDataSource db, String broker,
            String... properties) throws IOException {
        this(jar, name, work, db, broker, null, properties);
    }

    public PackagedTradeService(Path jar, String name, Path work, DriverManagerDataSource db, String broker,
            RedisContractCache redis, String... properties) throws IOException {
        Path directory = Files.createDirectory(work.resolve(name));
        log = directory.resolve("service.log");
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        address = "http://127.0.0.1:" + port;
        var args = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "-XX:ActiveProcessorCount=2", "-XX:TieredStopAtLevel=1", "-jar",
                jar.toAbsolutePath().toString(), "--server.address=127.0.0.1", "--server.port=" + port,
                "--spring.kafka.bootstrap-servers=" + broker, "--spring.datasource.url=" + db.getUrl(),
                "--spring.datasource.username=" + db.getUsername(), "--spring.datasource.hikari.maximum-pool-size=5",
                "--spring.data.redis.port=" + (redis == null ? 1 : redis.port()), "--emall.security.auth.enabled=false",
                "--management.tracing.enabled=false"));
        if (!List.of(properties).contains("--dubbo.enabled=true")) {
            args.add("--spring.profiles.active=trade-core");
            args.add("--dubbo.enabled=false");
        }
        args.addAll(List.of(properties));
        var command = new ProcessBuilder(args);
        var keep = Set.of("systemroot", "windir", "temp", "tmp", "tmpdir", "path", "home", "userprofile", "lang");
        command.environment().keySet().removeIf(k -> !keep.contains(k.toLowerCase(Locale.ROOT)));
        command.environment().put("EMALL_DB_PASSWORD", db.getPassword());
        if (redis != null) {
            command.environment().put("SPRING_DATA_REDIS_HOST", redis.host());
            command.environment().put("SPRING_DATA_REDIS_PASSWORD", redis.password());
        }
        process = command.directory(directory.toFile()).redirectErrorStream(true).redirectOutput(log.toFile()).start();
    }

    public String address() {
        return address;
    }

    public void awaitReady(HttpClient client) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(address + "/actuator/health/readiness"))
                .timeout(Duration.ofSeconds(3)).GET().build();
        long until = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        while (System.nanoTime() < until) {
            requireLive();
            try {
                if (client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return;
                }
            } catch (IOException ignored) {
                // The web listener may not have bound yet.
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Readiness timeout: " + tail());
    }

    public static byte[] commonBytecode(Path jar, String className) throws IOException {
        try (var app = new ZipFile(jar.toFile())) {
            var common = app.stream().filter(e -> e.getName().matches("BOOT-INF/lib/common-[^/]+[.]jar")).findFirst()
                    .orElseThrow();
            try (var lib = new ZipInputStream(app.getInputStream(common))) {
                for (var entry = lib.getNextEntry(); entry != null; entry = lib.getNextEntry()) {
                    if (entry.getName().equals(className.replace('.', '/') + ".class")) {
                        return lib.readAllBytes();
                    }
                }
            }
        }
        throw new IOException("Missing " + className + " in " + jar);
    }

    public void requireLive() throws IOException {
        if (!process.isAlive()) {
            throw new AssertionError("Service exited: " + tail());
        }
    }

    public String tail() throws IOException {
        try (var file = new RandomAccessFile(log.toFile(), "r")) {
            int size = (int) Math.min(file.length(), 12000);
            file.seek(file.length() - size);
            byte[] bytes = new byte[size];
            file.readFully(bytes);
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    @Override
    public void close() throws InterruptedException, IOException {
        if (process.isAlive()) {
            process.destroy();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                if (!process.waitFor(15, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Service process did not stop");
                }
            }
        }
        ProcessFiles.awaitRelease(log);
    }
}
