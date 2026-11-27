package com.emall.smoke;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

public final class CheckoutSmokeApplication {
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    private final HttpClient httpClient;
    private final String baseUrl;
    private final String setupAccessToken;

    CheckoutSmokeApplication(String baseUrl, String setupAccessToken) {
        this.baseUrl = trimTrailingSlash(baseUrl);
        this.setupAccessToken = setupAccessToken;
        this.httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    }

    public static void main(String[] args) throws Exception {
        String baseUrl =
                args.length > 0 ? args[0] : System.getenv().getOrDefault("EMALL_BASE_URL", "http://localhost:8080");
        String setupAccessToken = System.getenv().getOrDefault("EMALL_SMOKE_SETUP_ACCESS_TOKEN", "");
        CheckoutSmokeApplication smoke = new CheckoutSmokeApplication(baseUrl, setupAccessToken);
        if (args.length < 2 || "trade-core".equals(args[1])) {
            smoke.runCore();
        } else if ("authenticated".equals(args[1])) {
            smoke.run();
        } else {
            throw new IllegalArgumentException("Expected trade-core or authenticated");
        }
    }

    void runCore() throws IOException, InterruptedException {
        String suffix = java.util.UUID.randomUUID().toString();
        long skuId = post("/api/products",
                Map.of("spuId", 1, "title", "Smoke keyboard", "category", "office", "price", new BigDecimal("12.34")),
                null).required("data").required("skuId").longValue();
        write("PATCH", "/api/products/" + skuId + "/status", Map.of("status", "ON_SALE"), null, Map.of());
        post("/api/inventory/" + skuId + "/stock", Map.of("requestId", "stock-" + suffix, "quantity", 10), null);
        var request = Map.of("requestId", "order-" + suffix, "userId", 101L, "skuId", skuId, "quantity", 2,
                "clientType", "WEB", "deviceId", "smoke", "channel", "web");
        JsonNode order = post("/api/orders", request, null).required("data");
        long orderId = order.required("orderId").longValue();
        if (!"CREATED".equals(order.required("status").asText())
                || order.required("payableAmount").decimalValue().compareTo(new BigDecimal("24.68")) != 0
                || post("/api/orders", request, null).required("data").required("orderId").longValue() != orderId) {
            throw new IllegalStateException("Unexpected checkout price, state or duplicate order");
        }
        BigDecimal amount = order.required("payableAmount").decimalValue();
        long paymentId = post("/api/payments", Map.of("requestId", "pay-" + suffix, "orderId", orderId, "userId", 101L,
                "amount", amount, "channel", "mock"), null).required("data").required("paymentId").longValue();
        confirmMockPayment(paymentId, amount, suffix);
        for (int attempt = 0; attempt < 40; attempt++) {
            if ("PAID".equals(get("/api/orders/" + orderId, null).required("data").required("status").asText())) {
                JsonNode stock = get("/api/inventory/" + skuId, null).required("data");
                if (stock.required("reserved").longValue() != 0 || stock.required("sold").longValue() != 2) {
                    throw new IllegalStateException("Paid order did not consume exactly two stock units");
                }
                verifyMockRefund(paymentId, amount);
                System.out.printf("Core checkout and refund succeeded. skuId=%d, orderId=%d, paymentId=%d%n", skuId,
                        orderId, paymentId);
                return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Payment succeeded but order did not become PAID: " + orderId);
    }

    void run() throws IOException, InterruptedException {
        String suffix = String.valueOf(System.currentTimeMillis());
        String mobile = "155" + suffix.substring(suffix.length() - 8);
        String password = "SmokeCheckout!" + suffix;
        String registrationId = "smoke-registration-" + suffix;

        JsonNode registration = post("/api/identity/registrations",
                Map.of("mobile", mobile, "displayName", "smoke", "password", password), null,
                Map.of("Idempotency-Key", registrationId));
        long accountId = registration.path("data").path("accountId").asLong();
        awaitActiveRegistration(registrationId, accountId);
        JsonNode session = post("/api/identity/sessions",
                Map.of("subject", mobile, "password", password, "deviceId", "java-smoke"), null);
        String shopperAccessToken = session.path("data").path("accessToken").asText();
        if (shopperAccessToken.isBlank()) {
            throw new IllegalStateException("Identity login did not return an access token");
        }

        JsonNode user = get("/api/users/" + accountId, shopperAccessToken);

        long skuId =
                post("/api/products",
                        Map.of("spuId", 1L, "title", "Smoke keyboard", "category", "office", "price",
                                new BigDecimal("3799.00")),
                        setupAccessToken).required("data").required("skuId").longValue();
        write("PATCH", "/api/products/" + skuId + "/status", Map.of("status", "ON_SALE"), setupAccessToken, Map.of());

        post("/api/inventory/" + skuId + "/stock", Map.of("requestId", "smoke-stock-" + suffix, "quantity", 10),
                setupAccessToken);

        JsonNode order = post("/api/orders",
                Map.of("requestId", "smoke-order-" + suffix, "userId", user.path("data").path("userId").asLong(),
                        "skuId", skuId, "quantity", 1, "clientType", "WEB", "deviceId", "java-smoke", "channel",
                        "web-smoke"),
                shopperAccessToken);
        BigDecimal payableAmount = order.path("data").path("payableAmount").decimalValue();

        if (payableAmount.compareTo(new BigDecimal("3799.00")) != 0) {
            throw new IllegalStateException("Order did not retain the product quote");
        }

        JsonNode payment = post("/api/payments",
                Map.of("requestId", "smoke-payment-" + suffix, "orderId", order.path("data").path("orderId").asLong(),
                        "userId", user.path("data").path("userId").asLong(), "amount", payableAmount, "channel",
                        "mock"),
                shopperAccessToken);

        long paymentId = payment.path("data").path("paymentId").asLong();
        confirmMockPayment(paymentId, payableAmount, suffix);

        long orderId = order.required("data").required("orderId").longValue();
        for (int attempt = 0; attempt < 40; attempt++) {
            if ("PAID".equals(
                    get("/api/orders/" + orderId, shopperAccessToken).required("data").required("status").asText())) {
                System.out.printf("Checkout succeeded. orderId=%d, paymentId=%d%n", orderId, paymentId);
                return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("Order did not become PAID: " + orderId);
    }

    private void verifyMockRefund(long paymentId, BigDecimal amount) throws IOException, InterruptedException {
        String path = "/api/payments/" + paymentId;
        JsonNode result = post(path + "/refund", Map.of(), null).required("data");
        for (int attempt = 0; attempt < 120; attempt++) {
            if (result.required("paymentId").longValue() != paymentId
                    || amount.compareTo(result.required("amount").decimalValue()) != 0) {
                throw new IllegalStateException("Refund does not match the original payment");
            }
            String status = result.required("status").asText();
            if ("REFUNDED".equals(status)) {
                return;
            }
            if (!"REFUNDING".equals(status)) {
                throw new IllegalStateException("Unexpected refund status: " + status);
            }
            Thread.sleep(500);
            result = get(path, null).required("data");
        }
        throw new IllegalStateException("Refund did not settle: " + paymentId);
    }

    private void confirmMockPayment(long paymentId, BigDecimal payableAmount, String suffix)
            throws IOException, InterruptedException {
        String channelTradeNo = "test-pay-" + paymentId;
        Instant callbackTimestamp = Instant.now();
        String callbackNonce = "smoke-nonce-" + suffix;
        String signature = PaymentCallbackSignature.sign("mock", channelTradeNo, paymentId, payableAmount,
                callbackTimestamp, callbackNonce);
        JsonNode callback = post("/api/payments/" + paymentId + "/callbacks",
                Map.of("channel", "mock", "channelTradeNo", channelTradeNo, "paidAmount", payableAmount, "timestamp",
                        callbackTimestamp.toString(), "nonce", callbackNonce, "signature", signature),
                null);

        String status = callback.path("data").path("status").asText();
        if (!"SUCCEEDED".equals(status)) {
            throw new IllegalStateException("Payment callback failed with status " + status);
        }

    }

    private JsonNode post(String path, Object body, String accessToken) throws IOException, InterruptedException {
        return post(path, body, accessToken, Map.of());
    }

    private JsonNode post(String path, Object body, String accessToken, Map<String, String> headers)
            throws IOException, InterruptedException {
        return write("POST", path, body, accessToken, headers);
    }

    private JsonNode write(String method, String path, Object body, String accessToken, Map<String, String> headers)
            throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json").header("X-Device-Id", "java-smoke")
                .header("X-Client-Channel", "web-smoke");
        headers.forEach(builder::header);
        authorize(builder, accessToken);
        HttpRequest request = builder
                .method(method, HttpRequest.BodyPublishers.ofString(OBJECT_MAPPER.writeValueAsString(body))).build();
        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(
                    method + " " + path + " failed with HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode json = OBJECT_MAPPER.readTree(response.body());
        if (!json.path("success").asBoolean(false)) {
            throw new IllegalStateException(method + " " + path + " failed: " + response.body());
        }
        return json;
    }

    private JsonNode get(String path, String accessToken) throws IOException, InterruptedException {
        HttpRequest.Builder builder =
                HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10));
        authorize(builder, accessToken);
        HttpResponse<String> response = httpClient.send(builder.GET().build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IllegalStateException(
                    "GET " + path + " failed with HTTP " + response.statusCode() + ": " + response.body());
        }
        JsonNode json = OBJECT_MAPPER.readTree(response.body());
        if (!json.path("success").asBoolean(false)) {
            throw new IllegalStateException("GET " + path + " failed: " + response.body());
        }
        return json;
    }

    private void awaitActiveRegistration(String registrationId, long expectedAccountId)
            throws IOException, InterruptedException {
        String path = "/api/identity/registrations/" + registrationId;
        for (int attempt = 0; attempt < 40; attempt++) {
            JsonNode registration = get(path, null).path("data");
            if (registration.path("accountId").asLong() != expectedAccountId) {
                throw new IllegalStateException("registration account binding changed during projection");
            }
            if ("ACTIVE".equals(registration.path("accountStatus").asText())) {
                return;
            }
            Thread.sleep(250);
        }
        throw new IllegalStateException("identity registration did not become active: " + registrationId);
    }

    private static void authorize(HttpRequest.Builder builder, String accessToken) {
        if (accessToken != null && !accessToken.isBlank()) {
            builder.header("Authorization", "Bearer " + accessToken);
        }
    }

    private static String trimTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }
}
