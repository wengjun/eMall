package com.emall.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import org.junit.jupiter.api.Test;

class GatewayRoutingContractIT {
    @Test
    void shouldRouteCoreCommerceApisThroughGateway() throws Exception {
        ProductionHttpGate.assumeEnabled("EMALL_RUN_GATEWAY_CONTRACT_IT");
        String baseUrl = ProductionHttpGate.envOrDefault("EMALL_BASE_URL", "http://localhost:8080");
        String suffix = String.valueOf(System.currentTimeMillis());

        String setupToken = ProductionHttpGate.requireEnv("EMALL_SMOKE_SETUP_ACCESS_TOKEN");
        long skuId = ProductionHttpGate.createOnSaleProduct(baseUrl, suffix, new BigDecimal("1799.00"), setupToken);
        ProductionHttpGate.postJson(baseUrl, "/api/inventory/" + skuId + "/stock",
                Map.of("requestId", "routing-stock-" + skuId, "quantity", 5), null,
                Map.of("Authorization", "Bearer " + setupToken));

        assertThat(ProductionHttpGate.getJson(baseUrl, "/api/products/" + skuId).path("data").path("skuId").asLong())
                .isEqualTo(skuId);
        assertThat(ProductionHttpGate.getJson(baseUrl, "/api/products/" + skuId + "/quote?quantity=2").path("data")
                .path("subtotal").decimalValue()).isEqualByComparingTo(BigDecimal.valueOf(3598, 0));
    }
}
