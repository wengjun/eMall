package com.emall.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IdempotencyContractIT {
    @Test
    void shouldKeepOrderPaymentAndCallbackIdempotentAgainstRunningGateway() throws Exception {
        ProductionHttpGate.assumeEnabled("EMALL_RUN_IDEMPOTENCY_IT");
        String baseUrl = ProductionHttpGate.envOrDefault("EMALL_BASE_URL", "http://localhost:8080");
        String suffix = String.valueOf(System.currentTimeMillis());
        String setupToken = ProductionHttpGate.requireEnv("EMALL_SMOKE_SETUP_ACCESS_TOKEN");
        String mobile = "177" + suffix.substring(suffix.length() - 8);
        long userId = ProductionHttpGate.registerShopper(baseUrl, mobile, "idempotency");
        String shopperToken = ProductionHttpGate
                .postJson(baseUrl, "/api/identity/sessions",
                        Map.of("subject", mobile, "password", "ProductionIT12345", "deviceId", "contract"), null)
                .required("data").required("accessToken").asText();
        var shopper = Map.of("Authorization", "Bearer " + shopperToken);
        long skuId = ProductionHttpGate.createOnSaleProduct(baseUrl, suffix, new BigDecimal("2599.00"), setupToken);
        ProductionHttpGate.postJson(baseUrl, "/api/inventory/" + skuId + "/stock",
                Map.of("requestId", "it-stock-" + skuId, "quantity", 5), null,
                Map.of("Authorization", "Bearer " + setupToken));

        Map<String, Object> orderRequest = Map.of("requestId", "idem-order-" + suffix, "userId", userId, "skuId", skuId,
                "quantity", 1, "clientType", "APP", "deviceId", "app-device-" + suffix, "channel", "android-app");
        JsonNode firstOrder = ProductionHttpGate.postJson(baseUrl, "/api/orders", orderRequest, null, shopper);
        assertThat(firstOrder.required("data").required("payableAmount").decimalValue())
                .isEqualByComparingTo("2599.00");
        JsonNode secondOrder = ProductionHttpGate.postJson(baseUrl, "/api/orders", orderRequest, null, shopper);
        assertThat(firstOrder.path("data").path("clientType").asText()).isEqualTo("APP");
        assertThat(secondOrder.path("data").path("clientType").asText()).isEqualTo("APP");
        assertThat(firstOrder.path("data").path("deviceId").asText()).startsWith("app-device-");
        assertThat(firstOrder.path("data").path("channel").asText()).isEqualTo("android-app");
        assertThat(secondOrder.path("data").path("orderId").asLong())
                .isEqualTo(firstOrder.path("data").path("orderId").asLong());

        Map<String, Object> paymentRequest = Map.of("requestId", "idem-payment-" + suffix, "orderId",
                firstOrder.path("data").path("orderId").asLong(), "userId", userId, "amount",
                firstOrder.path("data").path("payableAmount").decimalValue(), "channel", "mock");
        JsonNode firstPayment = ProductionHttpGate.postJson(baseUrl, "/api/payments", paymentRequest, null, shopper);
        JsonNode secondPayment = ProductionHttpGate.postJson(baseUrl, "/api/payments", paymentRequest, null, shopper);
        assertThat(secondPayment.path("data").path("paymentId").asLong())
                .isEqualTo(firstPayment.path("data").path("paymentId").asLong());

        long paymentId = firstPayment.path("data").path("paymentId").asLong();
        String channelTradeNo = "idem-trade-" + suffix;
        BigDecimal paidAmount = firstOrder.path("data").path("payableAmount").decimalValue();
        Instant timestamp = Instant.now();
        String nonce = "idem-nonce-" + suffix;
        Map<String, Object> callbackRequest = Map.of("channel", "mock", "channelTradeNo", channelTradeNo, "paidAmount",
                paidAmount, "timestamp", timestamp, "nonce", nonce, "signature",
                PaymentCallbackSignature.sign("mock", channelTradeNo, paymentId, paidAmount, timestamp, nonce));
        JsonNode firstCallback = ProductionHttpGate.postJson(baseUrl, "/api/payments/" + paymentId + "/callbacks",
                callbackRequest, null);
        JsonNode secondCallback = ProductionHttpGate.postJson(baseUrl, "/api/payments/" + paymentId + "/callbacks",
                callbackRequest, null);
        assertThat(secondCallback.path("data").path("status").asText())
                .isEqualTo(firstCallback.path("data").path("status").asText()).isEqualTo("SUCCEEDED");
    }
}
