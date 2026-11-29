package com.emall.smoke;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class CheckoutSmokeApplicationTest {
    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void shouldTrimTrailingSlashFromBaseUrl() throws Exception {
        Method method = CheckoutSmokeApplication.class.getDeclaredMethod("trimTrailingSlash", String.class);
        method.setAccessible(true);

        assertThat(method.invoke(null, "http://localhost:8080/")).isEqualTo("http://localhost:8080");
        assertThat(method.invoke(null, "http://localhost:8080")).isEqualTo("http://localhost:8080");
    }

    @Test
    void authenticatedCheckoutRequiresBoundShopperCredentialsBeforeSetup() {
        var shopper = new CheckoutSmokeApplication("http://127.0.0.1:1", "setup-token");
        assertThatThrownBy(() -> shopper.run(0, "token")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> shopper.run(42, " ")).isInstanceOf(IllegalArgumentException.class);
        var noSetup = new CheckoutSmokeApplication("http://127.0.0.1:1", "");
        assertThatThrownBy(() -> noSetup.run(42, "token")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void shouldCompleteAuthenticatedCheckoutAgainstHttpGateway() throws Exception {
        Map<String, String> authorizationByPath = new ConcurrentHashMap<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> respond(exchange, authorizationByPath));
        server.start();

        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        new CheckoutSmokeApplication(baseUrl, "setup-token").run(70001L, "shopper-token");

        assertThat(authorizationByPath.keySet()).noneMatch(path -> path.startsWith("/api/identity/")
                || path.startsWith("/api/users/") || path.startsWith("/api/risk/"));
        assertThat(authorizationByPath.get("/api/products")).isEqualTo("Bearer setup-token");
        assertThat(authorizationByPath.get("/api/products/10001/status")).isEqualTo("Bearer setup-token");
        assertThat(authorizationByPath.get("/api/inventory/10001/stock")).isEqualTo("Bearer setup-token");
        assertThat(authorizationByPath.get("/api/orders")).isEqualTo("Bearer shopper-token");
        assertThat(authorizationByPath.get("/api/payments")).isEqualTo("Bearer shopper-token");
        assertThat(authorizationByPath.get("/api/payments/90001/callbacks")).isEmpty();
        assertThat(authorizationByPath.get("/api/orders/80001")).isEqualTo("Bearer shopper-token");
    }

    @Test
    void coreCheckoutRequiresOnlyFourRoutedServices() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String data = switch (exchange.getRequestURI().getPath()) {
                case "/api/products" -> "{\"skuId\":31}";
                case "/api/products/31/status", "/api/inventory/31/stock" -> "{}";
                case "/api/orders" -> "{\"orderId\":41,\"status\":\"CREATED\",\"payableAmount\":24.68}";
                case "/api/payments" -> "{\"paymentId\":51}";
                case "/api/payments/51/callbacks" -> "{\"status\":\"SUCCEEDED\"}";
                case "/api/payments/51/refund" -> "{\"paymentId\":51,\"amount\":24.68,\"status\":\"REFUNDING\"}";
                case "/api/payments/51" -> "{\"paymentId\":51,\"amount\":24.68,\"status\":\"REFUNDED\"}";
                case "/api/orders/41" -> "{\"status\":\"PAID\"}";
                case "/api/inventory/31" -> "{\"reserved\":0,\"sold\":2}";
                default -> null;
            };
            byte[] body = ("{\"success\":true,\"data\":" + data + "}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(data == null ? 404 : 200, body.length);
            try (var output = exchange.getResponseBody()) {
                output.write(body);
            }
        });
        server.start();
        CheckoutSmokeApplication.main(new String[]{"http://127.0.0.1:" + server.getAddress().getPort(), "trade-core"});
    }

    @Test
    void shouldCreateStablePaymentCallbackSignature() {
        Instant timestamp = Instant.parse("2026-07-12T00:00:00Z");

        String first = PaymentCallbackSignature.sign("secret", "mock", "trade-1", 90001L, new BigDecimal("3799.00"),
                timestamp, "nonce-1");
        String second = PaymentCallbackSignature.sign("secret", "mock", "trade-1", 90001L, new BigDecimal("3799"),
                timestamp, "nonce-1");

        assertThat(first).isEqualTo(second).isNotBlank();
        assertThat(PaymentCallbackSignature.sign("secret", "mock", "trade-2", 90001L, new BigDecimal("3799"), timestamp,
                "nonce-1")).isNotEqualTo(first);
    }

    private void respond(HttpExchange exchange, Map<String, String> authorizationByPath) throws IOException {
        String path = exchange.getRequestURI().getPath();
        authorizationByPath.put(path, header(exchange, "Authorization"));
        String response = switch (path) {
            case "/api/products" -> "{\"success\":true,\"data\":{\"skuId\":10001}}";
            case "/api/orders" -> "{\"success\":true,\"data\":{\"orderId\":80001,\"payableAmount\":3799}}";
            case "/api/payments" -> "{\"success\":true,\"data\":{\"paymentId\":90001}}";
            case "/api/payments/90001/callbacks" -> "{\"success\":true,\"data\":{\"status\":\"SUCCEEDED\"}}";
            case "/api/orders/80001" -> "{\"success\":true,\"data\":{\"status\":\"PAID\"}}";
            default -> "{\"success\":true,\"data\":{}}";
        };
        byte[] body = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        try (var output = exchange.getResponseBody()) {
            output.write(body);
        }
    }

    private String header(HttpExchange exchange, String name) {
        String value = exchange.getRequestHeaders().getFirst(name);
        return value == null ? "" : value;
    }
}
