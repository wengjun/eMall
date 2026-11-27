package com.emall.smoke;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ReservationResponseLossIT {
    @Test
    void committedReservationSurvivesLostResponseAndOrderReplay() throws Exception {
        ProductionHttpGate.assumeEnabled("EMALL_RUN_RESERVATION_LOSS_IT");
        String base = ProductionHttpGate.envOrDefault("EMALL_BASE_URL", "http://localhost:8080");
        String proxy = ProductionHttpGate.envOrDefault("EMALL_TEST_PROXY_URL", "http://localhost:18083");
        String key = "loss-" + UUID.randomUUID();
        long sku = ProductionHttpGate
                .postJson(base, "/api/products",
                        Map.of("spuId", 1, "title", key, "category", "test", "price", new BigDecimal("10.00")), null)
                .required("data").required("skuId").longValue();
        ProductionHttpGate.patchJson(base, "/api/products/" + sku + "/status", Map.of("status", "ON_SALE"), null);
        String inventory = "/api/inventory/" + sku;
        ProductionHttpGate.postJson(base, inventory + "/stock", Map.of("requestId", "stock-" + key, "quantity", 5),
                null);
        assertThat(ProductionHttpGate.postStatus(proxy, "/scenario/" + key, null)).isEqualTo(204);
        var request = Map.of("requestId", key, "userId", 101, "skuId", sku, "quantity", 2, "clientType", "WEB");
        var first = ProductionHttpGate.postJson(base, "/api/orders", request, null).required("data");
        var replay = ProductionHttpGate.postJson(base, "/api/orders", request, null).required("data");
        assertThat(replay.required("orderId")).isEqualTo(first.required("orderId"));
        var order = ProductionHttpGate.getJson(base, "/api/orders/" + first.required("orderId").longValue())
                .required("data");
        assertThat(order.required("status").textValue()).isEqualTo("CREATED");
        assertThat(order.required("inventoryReservationId").textValue()).isEqualTo(key);
        var stock = ProductionHttpGate.getJson(base, inventory).required("data");
        assertThat(stock.required("total").longValue()).isEqualTo(5);
        assertThat(stock.required("reserved").longValue()).isEqualTo(2);
        assertThat(stock.required("sold").longValue()).isZero();
        assertThat(ProductionHttpGate.getText(proxy, "/scenario/" + key)).isEqualTo("2:1");
    }
}
