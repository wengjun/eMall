package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.FileSystemException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

@EnabledIfSystemProperty(named = "emall.gateway.acceptance.jar", matches = ".+")
class PackagedGatewayObservationIT {
    @TempDir
    Path work;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build();
    private final String java = Path.of(System.getProperty("java.home"), "bin",
            System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java").toString();

    @Test
    void observesFiveThenTwoThenZeroAcrossIndependentGatewayProcesses() throws Exception {
        var pool = Executors.newFixedThreadPool(5);
        var entered = new CountDownLatch(5);
        var releaseA = new CountDownLatch(1);
        var releaseB = new CountDownLatch(1);
        var backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.setExecutor(pool);
        backend.createContext("/hold/", exchange -> {
            try (exchange) {
                entered.countDown();
                var release = exchange.getRequestURI().getPath().endsWith("a") ? releaseA : releaseB;
                try {
                    if (!release.await(60, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("observation did not finish");
                    }
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    return;
                }
                exchange.sendResponseHeaders(200, -1);
            }
        });
        backend.start();
        var processes = new ArrayList<Process>();
        try {
            var a = startGateway(backend.getAddress().getPort(), processes);
            var b = startGateway(backend.getAddress().getPort(), processes);
            var aRequests = List.of(hold(a, "a"), hold(a, "a"), hold(a, "a"));
            var bRequests = List.of(hold(b, "b"), hold(b, "b"));
            assertThat(entered.await(15, TimeUnit.SECONDS)).isTrue();
            assertSample(a, b, 5);
            releaseA.countDown();
            awaitReplies(aRequests);
            assertSample(a, b, 2);
            releaseB.countDown();
            awaitReplies(bRequests);
            assertSample(a, b, 0);
        } finally {
            releaseA.countDown();
            releaseB.countDown();
            for (var process : processes) {
                stop(process);
            }
            backend.stop(0);
            pool.shutdownNow();
        }
    }

    private URI startGateway(int backend, List<Process> processes) throws Exception {
        int port;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            port = socket.getLocalPort();
        }
        Path log = work.resolve("gateway-" + port + ".log");
        var jar = Path.of(System.getProperty("emall.gateway.acceptance.jar")).toRealPath();
        var process = new ProcessBuilder(java, "-Xmx256m", "-XX:ActiveProcessorCount=2", "-jar", jar.toString(),
                "--spring.config.name=isolated-observation", "--server.address=127.0.0.1", "--server.port=" + port,
                "--spring.application.name=gateway", "--spring.cloud.nacos.discovery.enabled=false",
                "--spring.cloud.nacos.config.enabled=false", "--spring.cloud.nacos.config.import-check.enabled=false",
                "--spring.cloud.sentinel.enabled=false", "--management.tracing.enabled=false",
                "--emall.security.auth.enabled=false", "--management.endpoints.web.exposure.include=metrics",
                "--emall.gateway.concurrency.request-timeout=90s", "--spring.cloud.gateway.routes[0].id=held",
                "--spring.cloud.gateway.routes[0].predicates[0]=Path=/hold/**",
                "--spring.cloud.gateway.routes[0].uri=http://127.0.0.1:" + backend).directory(work.toFile())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        processes.add(process);
        var origin = URI.create("http://127.0.0.1:" + port);
        var readiness = HttpRequest.newBuilder(origin.resolve("/actuator/metrics/emall.gateway.routed.started"))
                .timeout(Duration.ofSeconds(2)).build();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        while (process.isAlive() && System.nanoTime() < deadline) {
            try {
                if (http.send(readiness, HttpResponse.BodyHandlers.discarding()).statusCode() == 200) {
                    return origin;
                }
            } catch (java.io.IOException ignored) {
                // A new process may not have bound its port yet.
            }
            Thread.sleep(100);
        }
        throw new AssertionError("isolated gateway did not start: " + Files.readString(log));
    }

    private CompletableFuture<HttpResponse<Void>> hold(URI pod, String group) {
        return http.sendAsync(
                HttpRequest.newBuilder(pod.resolve("/hold/" + group)).timeout(Duration.ofSeconds(60)).build(),
                HttpResponse.BodyHandlers.discarding());
    }

    private void awaitReplies(List<CompletableFuture<HttpResponse<Void>>> replies) throws Exception {
        for (var reply : replies) {
            assertThat(reply.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        }
    }

    private void assertSample(URI a, URI b, long expected) throws Exception {
        Path tool;
        try (var jars = Files.newDirectoryStream(Path.of("target"), "loadtest-*-all.jar")) {
            var paths = new ArrayList<Path>();
            jars.forEach(paths::add);
            assertThat(paths).hasSize(1);
            tool = paths.get(0).toRealPath();
        }
        var output = work.resolve("observation-" + expected + ".json");
        var observer = new ProcessBuilder(java, "-Xmx96m", "-jar", tool.toString(), "--observe-gateway-inflight",
                "two-process-test", a.toString(), b.toString()).directory(work.toFile()).redirectOutput(output.toFile())
                .redirectError(work.resolve("observer-" + expected + ".log").toFile()).start();
        try {
            assertThat(observer.waitFor(20, TimeUnit.SECONDS)).isTrue();
            assertThat(observer.exitValue()).as(Files.readString(work.resolve("observer-" + expected + ".log")))
                    .isZero();
            JsonNode sample = new ObjectMapper().readTree(output.toFile());
            assertThat(sample.required("routedHttpInflightLowerBound").longValue()).isEqualTo(expected);
            var pods = sample.required("pods");
            assertThat(pods.size()).isEqualTo(2);
            assertThat(pods.get(0).required("incarnation").asText())
                    .isNotEqualTo(pods.get(1).required("incarnation").asText());
        } finally {
            stop(observer);
        }
    }

    private void stop(Process process) throws InterruptedException {
        if (process.isAlive()) {
            process.destroyForcibly();
            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
        }
    }

    @AfterEach
    void awaitGatewayLogs() {
        if (!System.getProperty("os.name").startsWith("Windows")) {
            return;
        }
        // A terminated Windows process may still own the redirected logs during JUnit
        // cleanup.
        org.awaitility.Awaitility.await().atMost(5, TimeUnit.SECONDS)
                .ignoreExceptionsInstanceOf(FileSystemException.class).until(() -> {
                    try (var files = Files.newDirectoryStream(work, "gateway-*.log")) {
                        for (var log : files) {
                            Files.newByteChannel(log, StandardOpenOption.READ,
                                    com.sun.nio.file.ExtendedOpenOption.NOSHARE_WRITE).close();
                        }
                    }
                    return true;
                });
    }
}
