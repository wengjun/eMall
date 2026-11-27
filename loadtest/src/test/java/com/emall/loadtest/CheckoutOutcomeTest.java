package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CheckoutOutcomeTest {
    private final RequestResult accepted = new RequestResult(true, 100, 201, "");

    @Test
    void onlyCountsCreatedOrdersWithAnId() {
        assertThat(outcome("CREATED", 101L)).isEqualTo(accepted);
        assertThat(outcome("PENDING_RETRY", 102L)).isEqualTo(new RequestResult(false, 100, 201, "order-pending-retry"));
        assertThat(outcome("CREATED", 0L).success()).isFalse();
        assertThat(CheckoutHttpRequestDispatcher.checkoutOutcome(accepted, "invalid").success()).isFalse();
    }

    private RequestResult outcome(String status, long id) {
        String body = "{\"success\":true,\"data\":{\"orderId\":" + id + ",\"status\":\"" + status + "\"}}";
        return CheckoutHttpRequestDispatcher.checkoutOutcome(accepted, body);
    }
}
