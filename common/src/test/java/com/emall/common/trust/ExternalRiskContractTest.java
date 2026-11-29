package com.emall.common.trust;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.emall.common.security.AuthSecurityProperties;
import com.emall.common.security.AuthTokenCodec;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class ExternalRiskContractTest {
    @ParameterizedTest
    @CsvSource({"'{}', BLOCK", "'{\"level\":null}', BLOCK", "'{\"level\":\"PASS\"}', PASS"})
    void requiresAnExplicitRiskDecision(String data, RiskLevel expected) {
        var builder = RestClient.builder().baseUrl("https://risk.test");
        var server = MockRestServiceServer.bindTo(builder).build();
        server.expect(once(), requestTo("https://risk.test/api/risk/evaluate"))
                .andRespond(withSuccess("{\"success\":true,\"data\":" + data + "}", MediaType.APPLICATION_JSON));
        var properties = new RiskTrustProperties();
        properties.setFailClosed(true);
        var codec = new AuthTokenCodec(new ObjectMapper().findAndRegisterModules(), new AuthSecurityProperties());
        var provider = new RemoteRiskEvaluator(builder.build(), properties, codec, "order");
        var request = new RiskEvaluationRequest(RiskScene.ORDER_CREATE, "42", "web", "127.0.0.1", BigDecimal.TEN, 1);
        assertThat(provider.evaluate(request).level()).isEqualTo(expected);
        server.verify();
    }
}
