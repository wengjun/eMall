package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

import java.math.BigDecimal;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class MarketingClientTest {
    @Test
    void disabledPromotionsKeepTheQuotedPriceWithoutCallingMarketing() {
        RestClient http = mock(RestClient.class);
        var quote = new MarketingClient(http, "http", false).quote(21L, new BigDecimal("119.97"));
        assertThat(quote.payableAmount()).isEqualByComparingTo("119.97");
        assertThat(quote.discountAmount()).isZero();
        assertThat(quote.couponId()).isNull();
        verifyNoInteractions(http);
    }
}
