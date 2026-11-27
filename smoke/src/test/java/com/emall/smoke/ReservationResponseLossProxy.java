package com.emall.smoke;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Test-only reverse proxy. Drop one response after the real inventory service
 * has accepted the reservation.
 */
public final class ReservationResponseLossProxy {
    private static final String RESERVE = "/api/inventory/reservations";
    private final HttpClient client = HttpClient.newHttpClient();
    private final AtomicReference<Scenario> armed = new AtomicReference<>();

    public static void main(String[] args) throws IOException {
        var proxy = new ReservationResponseLossProxy();
        var server = HttpServer.create(new InetSocketAddress(18083), 16);
        server.createContext("/ready", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.createContext("/scenario/", proxy::scenario);
        server.createContext(RESERVE, proxy::forward);
        server.start();
    }

    private void scenario(HttpExchange exchange) throws IOException {
        try (exchange) {
            String key = exchange.getRequestURI().getPath().substring("/scenario/".length());
            if (!key.matches("loss-[0-9a-f-]{36}")) {
                exchange.sendResponseHeaders(400, -1);
            } else if ("POST".equals(exchange.getRequestMethod())) {
                armed.set(new Scenario(key, new AtomicInteger(), new AtomicInteger()));
                exchange.sendResponseHeaders(204, -1);
            } else {
                var scenario = armed.get();
                if (scenario == null || !key.equals(scenario.key())) {
                    exchange.sendResponseHeaders(404, -1);
                    return;
                }
                byte[] counts =
                        (scenario.calls().get() + ":" + scenario.drops().get()).getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, counts.length);
                exchange.getResponseBody().write(counts);
            }
        }
    }

    private void forward(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getRawPath();
            var key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
            var target = HttpRequest.newBuilder(URI.create("http://inventory:8083" + path))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json");
            if (key != null) {
                target.header("Idempotency-Key", key);
            }
            var body = exchange.getRequestBody().readAllBytes();
            var request =
                    target.method(exchange.getRequestMethod(), HttpRequest.BodyPublishers.ofByteArray(body)).build();
            var scenario = armed.get();
            boolean match = scenario != null && scenario.key().equals(key) && RESERVE.equals(path)
                    && "POST".equals(exchange.getRequestMethod());
            if (match) {
                scenario.calls().incrementAndGet();
            }
            var reply = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            if (match && reply.statusCode() == 202 && scenario.drops().compareAndSet(0, 1)) {
                return;
            }
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(reply.statusCode(), reply.body().length);
            exchange.getResponseBody().write(reply.body());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException(ex);
        }
    }

    private record Scenario(String key, AtomicInteger calls, AtomicInteger drops) {
    }
}
