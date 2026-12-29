package com.emall.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.gateway.GatewayApplication;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.cloud.gateway.route.builder.RouteLocatorBuilder;
import org.springframework.context.annotation.Bean;
import reactor.core.publisher.Sinks;

@SpringBootTest(classes = {GatewayApplication.class, RoutedExchangeActuatorIT.Probe.class},
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.main.web-application-type=reactive", "management.tracing.enabled=false",
                "emall.security.auth.enabled=false", "emall.gateway.concurrency.per-pod=3",
                "emall.gateway.concurrency.per-route=2"})
class RoutedExchangeActuatorIT {
    @TestConfiguration(proxyBeanMethods = false)
    static class Probe {
        private final CountDownLatch both = new CountDownLatch(2);
        private final Sinks.Empty<Void> release = Sinks.empty();

        @Bean
        RouteLocator observationRoute(RouteLocatorBuilder routes) {
            return routes.routes().route("held-exchange", r -> r.path("/probe/hold").filters(f -> f.filter((e, c) -> {
                both.countDown();
                return release.asMono();
            })).uri("no://op")).build();
        }
    }

    @LocalServerPort
    int port;
    @Autowired
    Probe probe;
    @Autowired
    ObjectMapper json;
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void countsRoutedRequestsButNotActuatorScrapes() throws Exception {
        var baseline = metric("started");
        var first = http.sendAsync(request("/probe/hold"), HttpResponse.BodyHandlers.discarding());
        var second = http.sendAsync(request("/probe/hold"), HttpResponse.BodyHandlers.discarding());
        try {
            assertThat(probe.both.await(10, TimeUnit.SECONDS)).isTrue();
            var rejected = http.send(request("/probe/hold"), HttpResponse.BodyHandlers.discarding());
            assertThat(rejected.statusCode()).isEqualTo(503);
            assertThat(rejected.headers().firstValue("Retry-After")).contains("1");
            var started = metric("started");
            var finished = metric("finished");
            assertThat(incarnation(started)).isEqualTo(incarnation(finished));
            assertThat(count(started) - count(baseline)).isEqualTo(2);
            assertThat(count(started) - count(finished)).isEqualTo(2);
        } finally {
            probe.release.tryEmitEmpty();
        }
        assertThat(first.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(second.get(10, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
        assertThat(http.send(request("/probe/hold"), HttpResponse.BodyHandlers.discarding()).statusCode())
                .isEqualTo(200);
        assertThat(count(metric("started")) - count(baseline)).isEqualTo(3);
        assertThat(count(metric("finished"))).isEqualTo(count(metric("started")));
    }

    private HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path)).timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json").GET().build();
    }

    private JsonNode metric(String phase) throws Exception {
        var reply = http.send(request("/actuator/metrics/emall.gateway.routed." + phase),
                HttpResponse.BodyHandlers.ofString());
        assertThat(reply.statusCode()).as(reply.body()).isEqualTo(200);
        return json.readTree(reply.body());
    }

    private long count(JsonNode metric) {
        var measures = metric.required("measurements");
        assertThat(measures.size()).isOne();
        assertThat(measures.get(0).required("statistic").asText()).isEqualTo("COUNT");
        return measures.get(0).required("value").longValue();
    }

    private String incarnation(JsonNode metric) {
        for (var tag : metric.required("availableTags")) {
            if ("incarnation".equals(tag.required("tag").asText())) {
                assertThat(tag.required("values").size()).isOne();
                return java.util.UUID.fromString(tag.get("values").get(0).asText()).toString();
            }
        }
        throw new AssertionError("incarnation is missing: " + metric);
    }
}
