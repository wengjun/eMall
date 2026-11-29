package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.exception.BusinessException;
import com.emall.common.web.OutboundDeadline;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.client.RestClient;

class DirectoryHttpTransportIT {
    private static final String HASH = "a".repeat(64);
    private static final String ABSENT = "{\"success\":true,\"data\":{\"namespace\":\"user-mobile\","
            + "\"lookupHash\":\"" + HASH + "\",\"outcome\":\"ABSENT\"}}";
    private final CountDownLatch received = new CountDownLatch(1);
    private final CountDownLatch resume = new CountDownLatch(1);
    private final ExecutorService executor = Executors.newCachedThreadPool();
    private final io.micrometer.core.instrument.simple.SimpleMeterRegistry meters =
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
    private HttpServer server;
    private ApplicationContextRunner context;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(executor);
        server.start();
        context = new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ShardRoutingAutoConfiguration.class))
                .withBean(RestClient.Builder.class, RestClient::builder)
                .withBean(io.micrometer.core.instrument.MeterRegistry.class, () -> meters)
                .withPropertyValues("spring.application.name=user", "emall.sharding.virtual-shard-count=16",
                        "emall.sharding.route-directory.endpoint=http://127.0.0.1:" + server.getAddress().getPort(),
                        "emall.sharding.route-directory.http.point-timeout=4s",
                        "emall.sharding.route-directory.http.maintenance-timeout=6s",
                        "emall.sharding.route-directory.http.point-concurrency=1",
                        "emall.sharding.route-directory.http.maintenance-concurrency=1",
                        "emall.sharding.route-directory.http.point-response-bytes=1024");
    }

    @AfterEach
    void stop() {
        resume.countDown();
        server.stop(0);
        executor.shutdownNow();
    }

    @Test
    void stalledScanCannotConsumeThePointSlotOrQueueAnotherMaintenanceRequest() {
        var hits = new AtomicInteger();
        server.createContext("/internal/shard-routes", exchange -> {
            if (exchange.getRequestURI().getPath().equals("/internal/shard-routes")) {
                hits.incrementAndGet();
                stalled(exchange, 200, "{", "\"success\":true,\"data\":{\"routes\":[]}}");
            } else {
                send(exchange, 200, ABSENT);
            }
        });
        context.run(ctx -> {
            var directory = ctx.getBean(ShardRouteDirectory.class);
            var placements = ctx.getBean(VirtualShardPlacementProvider.class);
            var scan = executor.submit(() -> directory.scan(null, 50));
            assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(meters.get("emall.directory.http.inflight").tag("lane", "maintenance").gauge().value()).isOne();
            assertThatThrownBy(() -> placements.activePhysicalPlacements("user", "users", ShardAccessMode.WRITE))
                    .hasRootCauseMessage("directory concurrency limit reached");
            assertThat(directory.resolve("user-mobile", HASH)).isEmpty();
            resume.countDown();
            assertThat(scan.get(3, TimeUnit.SECONDS).routes()).isEmpty();
            assertThat(directory.scan(null, 50).routes()).isEmpty();
            assertThat(hits).hasValue(2);
            assertThat(meters.get("emall.directory.http.failures").tags("lane", "maintenance", "reason", "saturated")
                    .counter().count()).isOne();
        });
    }

    @Test
    void ambiguousWriteTimesOutAfterHeadersAndReleasesThePointSlot() {
        var writes = new AtomicInteger();
        server.createContext("/internal/shard-routes", exchange -> {
            if (exchange.getRequestMethod().equals("PUT")) {
                writes.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                stalled(exchange, 200, "{", "}");
            } else {
                send(exchange, 200, ABSENT);
            }
        });
        context.run(ctx -> {
            var directory = ctx.getBean(ShardRouteDirectory.class);
            assertThat(directory.resolve("user-mobile", HASH)).isEmpty();
            var write = executor.submit(() -> {
                try (var ignored = OutboundDeadline.start(Duration.ofMillis(900))) {
                    return directory.bind("user-mobile", HASH, 42, null, true);
                }
            });
            assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> write.get(3, TimeUnit.SECONDS))
                    .hasRootCauseMessage("directory response deadline elapsed");
            assertThat(directory.resolve("user-mobile", HASH)).isEmpty();
            assertThat(writes).hasValue(1);
            assertThat(meters.get("emall.directory.http.failures").tags("lane", "point", "reason", "timeout").counter()
                    .count()).isOne();
        });
    }

    @Test
    void overLimitChunkedBodyIsRejectedBeforeDeserialization() {
        server.createContext("/internal/shard-routes", exchange -> send(exchange, 200, " ".repeat(1025)));
        // This case measures the byte cap, not loopback connection startup or the
        // request deadline.
        context.withPropertyValues("emall.sharding.route-directory.http.connect-timeout=3s",
                "emall.sharding.route-directory.http.point-timeout=20s").run(ctx -> {
                    assertThatThrownBy(() -> ctx.getBean(ShardRouteDirectory.class).resolve("user-mobile", HASH))
                            .hasRootCauseMessage("directory response exceeds configured byte limit");
                    assertThat(meters.get("emall.directory.http.failures").tags("lane", "point", "reason", "oversized")
                            .counter().count()).isOne();
                });
    }

    @Test
    void denialAtHeadersRevokesCachedPointEvenWhenTheErrorBodyStalls() {
        var points = new AtomicInteger();
        server.createContext("/internal/virtual-shards/verified/user", exchange -> {
            if (exchange.getRequestURI().getPath().endsWith("/1")) {
                if (points.incrementAndGet() == 1) {
                    String digest = exchange.getRequestHeaders().getFirst(VerifiedShardDirectory.LAYOUT_HEADER);
                    send(exchange, 200, "{\"success\":true,\"data\":{\"namespace\":\"user\",\"requestedShard\":1,"
                            + "\"virtualShardCount\":16,\"layoutSha256\":\"" + digest + "\",\"overrides\":[]}}");
                } else {
                    send(exchange, 409, "{}");
                }
            } else {
                stalled(exchange, 409, "{", "}");
            }
        });
        context.run(ctx -> {
            var placements = ctx.getBean(VirtualShardPlacementProvider.class);
            assertThat(placements.resolve("user", 1, ShardAccessMode.WRITE)).isNotNull();
            var scan =
                    executor.submit(() -> placements.activePhysicalPlacements("user", "users", ShardAccessMode.READ));
            assertThat(received.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> scan.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> placements.resolve("user", 1, ShardAccessMode.READ))
                    .isInstanceOf(BusinessException.class);
            assertThat(points).hasValue(2);
        });
    }

    private void send(HttpExchange exchange, int status, String body) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, 0);
            exchange.getResponseBody().write(body.getBytes(StandardCharsets.UTF_8));
        }
    }

    private void stalled(HttpExchange exchange, int status, String prefix, String suffix) throws IOException {
        try (exchange) {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, 0);
            exchange.getResponseBody().write(prefix.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            received.countDown();
            try {
                if (resume.await(15, TimeUnit.SECONDS)) {
                    exchange.getResponseBody().write(suffix.getBytes(StandardCharsets.UTF_8));
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
