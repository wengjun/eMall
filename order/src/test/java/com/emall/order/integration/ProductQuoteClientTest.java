package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.emall.common.exception.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class ProductQuoteClientTest {
    private final RestClient.Builder builder = RestClient.builder().baseUrl("http://product");
    private final MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
    private final ProductQuoteClient client = new ProductQuoteClient(builder.build());

    @Test
    void readsTheAuthoritativeQuoteForThisSkuAndQuantity() {
        respond(true, 7, 2, "24.68", "CNY");
        var quote = client.quote(7, 2);
        assertThat(quote.subtotal()).isEqualByComparingTo("24.68");
        assertThat(quote.priceVersion()).isEqualTo(4L);
        server.verify();
    }

    @ParameterizedTest
    @CsvSource({"true,8,2,24.68,CNY", "true,7,1,12.34,CNY", "true,7,2,0,CNY", "true,7,2,24.68,USD",
            "false,7,2,24.68,CNY"})
    void rejectsUnusableQuotes(boolean success, long sku, int quantity, String subtotal, String currency) {
        respond(success, sku, quantity, subtotal, currency);
        assertThatThrownBy(() -> client.quote(7, 2)).isInstanceOf(BusinessException.class);
        server.verify();
    }

    @Test
    void classifiesTransportFailureEvenWithoutSentinel() {
        server.expect(requestTo("http://product/api/products/7/quote?quantity=2"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withServerError());
        assertThatThrownBy(() -> client.quote(7, 2)).isInstanceOfSatisfying(BusinessException.class,
                error -> assertThat(error.errorCode())
                        .isEqualTo(com.emall.common.api.ErrorCode.DOWNSTREAM_UNAVAILABLE));
        server.verify();
    }

    private void respond(boolean success, long sku, int quantity, String subtotal, String currency) {
        String body = """
                {"success":%s,"data":{"skuId":%d,"unitPrice":12.34,"quantity":%d,
                "subtotal":%s,"currency":"%s","priceVersion":4,"quotedAt":"2026-01-01T00:00:00Z"}}
                """.formatted(success, sku, quantity, subtotal, currency);
        server.expect(requestTo("http://product/api/products/7/quote?quantity=2")).andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
    }
}
