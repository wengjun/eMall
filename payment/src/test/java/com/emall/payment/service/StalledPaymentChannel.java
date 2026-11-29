package com.emall.payment.service;

import com.emall.payment.channel.ChannelOperationStatus;
import com.emall.payment.channel.ChannelPaymentResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Accepts payment once, stalls its HTTP response, and serves the original
 * result by merchant ID.
 */
final class StalledPaymentChannel implements AutoCloseable {
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, byte[]> receipts = new ConcurrentHashMap<>();
    private final AtomicInteger posts = new AtomicInteger();
    private final AtomicInteger lookups = new AtomicInteger();
    private final CountDownLatch stalled = new CountDownLatch(2);
    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService workers = Executors.newFixedThreadPool(4);
    private final HttpServer server;
    private final long bodyStallOrder;

    StalledPaymentChannel(long bodyStallOrder) throws IOException {
        this.bodyStallOrder = bodyStallOrder;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(workers);
        server.createContext("/v1/payments", this::handle);
        server.start();
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            if (exchange.getRequestMethod().equals("POST") && path.equals("/v1/payments")) {
                posts.incrementAndGet();
                var request = json.readTree(exchange.getRequestBody());
                String id = request.required("paymentId").asText();
                if (!("pay-" + id).equals(exchange.getRequestHeaders().getFirst("Idempotency-Key"))) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var result = new ChannelPaymentResult("captured-" + id, ChannelOperationStatus.SUCCEEDED,
                        request.required("amount").decimalValue(), request.required("currency").asText(), "accepted");
                byte[] encoded = json.writeValueAsBytes(result);
                receipts.putIfAbsent("/v1/payments/test/merchant/" + id, encoded);
                if (request.required("orderId").asLong() == bodyStallOrder) {
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, encoded.length);
                    exchange.getResponseBody().write(encoded, 0, 1);
                    exchange.getResponseBody().flush();
                }
                stalled.countDown();
                try {
                    release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
            } else if (exchange.getRequestMethod().equals("GET") && receipts.containsKey(path)) {
                lookups.incrementAndGet();
                byte[] response = receipts.get(path);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
        }
    }

    boolean awaitBoth(Duration duration) throws InterruptedException {
        return stalled.await(duration.toMillis(), TimeUnit.MILLISECONDS);
    }

    int postCount() {
        return posts.get();
    }

    int lookupCount() {
        return lookups.get();
    }

    @Override
    public void close() {
        release.countDown();
        server.stop(0);
        workers.shutdownNow();
    }
}
