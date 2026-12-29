package com.emall.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import com.emall.gateway.GatewayApplication;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.testsupport.RedisContractCache;
import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(classes = GatewayApplication.class, webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.main.web-application-type=reactive", "management.tracing.enabled=false",
                "emall.security.auth.enabled=false"})
@DirtiesContext
class GatewayOverloadRecoveryIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> work);
    private static final AtomicInteger orders = new AtomicInteger();
    private static final AtomicInteger status = new AtomicInteger(502);
    private static HttpServer backend;
    @LocalServerPort
    int port;
    @Autowired
    MeterRegistry meters;
    @Autowired
    RedisConnectionFactory redis;
    private final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    static void startBackend() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/api/orders/", exchange -> {
            try (exchange) {
                orders.incrementAndGet();
                exchange.sendResponseHeaders(status.get(), -1);
            }
        });
        backend.createContext("/api/payments/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, -1);
            }
        });
        backend.start();
    }

    @AfterAll
    static void stopBackend() {
        if (backend != null) {
            backend.stop(0);
        }
    }

    @DynamicPropertySource
    static void endpoints(DynamicPropertyRegistry properties) {
        properties.add("spring.data.redis.host", REDIS::host);
        properties.add("spring.data.redis.port", REDIS::port);
        properties.add("spring.data.redis.password", REDIS::password);
        properties.add("EMALL_ORDER_URL", () -> "http://127.0.0.1:" + backend.getAddress().getPort());
        properties.add("EMALL_PAYMENT_URL", () -> "http://127.0.0.1:" + backend.getAddress().getPort());
    }

    @Test
    void failedOrdersStopReachingTheBackendAndRecoverIndependentlyOfPayments() throws Exception {
        var policy = AdaptiveRecoveryPolicy.standard();
        var ratio = meters.get("emall.gateway.recovery.ratio").tag("route", "order").gauge();
        for (int i = 0; i < policy.failureThreshold(); i++) {
            assertThat(call("orders").statusCode()).isEqualTo(502);
        }
        await().until(() -> ratio.value() == 0);
        try (var connection = redis.getConnection()) {
            // Both the global and subject rate limiters must have persisted their token
            // buckets.
            assertThat(connection.serverCommands().dbSize()).isGreaterThanOrEqualTo(4L);
        }
        status.set(200);
        var denied = call("orders");
        assertThat(denied.statusCode()).isEqualTo(503);
        assertThat(denied.headers().firstValue("Retry-After")).contains("1");
        assertThat(call("payments").statusCode()).isEqualTo(200);
        assertThat(orders).hasValue(policy.failureThreshold());

        await().atMost(policy.openDuration().plusSeconds(10)).pollInterval(Duration.ofMillis(500))
                .until(() -> call("orders").statusCode() == 200);
        assertThat(orders).hasValue(policy.failureThreshold() + 1);
        assertThat(ratio.value()).isEqualTo(policy.halfOpenInitialTrafficRatio());
        await().atMost(Duration.ofSeconds(10)).until(
                () -> call("orders").statusCode() == 200 && ratio.value() > policy.halfOpenInitialTrafficRatio());
        assertThat(ratio.value()).isLessThan(1);
    }

    private HttpResponse<Void> call(String route) throws Exception {
        var uri = URI.create("http://127.0.0.1:" + port + "/api/" + route + "/42");
        var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(10)).GET().build();
        return http.send(request, HttpResponse.BodyHandlers.discarding());
    }
}
