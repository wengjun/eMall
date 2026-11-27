package com.emall.payment.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class OrderClientTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void confirmationUsesTheOrderDecisionNotJustHttpStatus(boolean confirmed) {
        var builder = RestClient.builder().baseUrl("http://order");
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("http://order/api/orders/11/confirm-payment"))
                .andRespond(withSuccess("{\"success\":true,\"data\":" + confirmed + "}", MediaType.APPLICATION_JSON));
        boolean result = new OrderClient(builder.build()).confirmPayment(11L, 22L, BigDecimal.TEN, "CNY", "test-22");
        assertThat(result).isEqualTo(confirmed);
        server.verify();
    }
}
