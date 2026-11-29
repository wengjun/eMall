package com.emall.payment.channel;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.web.OutboundDeadline;
import com.emall.common.web.OutboundHttpClientFactory;
import java.math.BigDecimal;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpPaymentChannelBudgetTest {
    @Test
    void eachOperationCapsTheInheritedDeadlineAndRestoresItOnReturn() {
        var config = new PaymentChannelProperties();
        config.setTimeout(Duration.ofSeconds(30));
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var factory = mock(OutboundHttpClientFactory.class);
        when(factory.restClient("payment-channel", config.getBaseUrl())).thenReturn(builder.build());
        var channel = new HttpPaymentChannelClient(factory, config);
        server.expect(ExpectedCount.times(3),
                request -> assertThat(OutboundDeadline.remainingMillis(Long.MAX_VALUE)).isBetween(1L, 30000L))
                .andRespond(withSuccess("{\"channelTradeNo\":\"trade\",\"status\":\"PROCESSING\"}",
                        MediaType.APPLICATION_JSON));
        server.expect(ExpectedCount.times(2),
                request -> assertThat(OutboundDeadline.remainingMillis(Long.MAX_VALUE)).isBetween(1L, 5000L))
                .andRespond(withSuccess("{\"channelRefundNo\":\"refund\",\"status\":\"PROCESSING\"}",
                        MediaType.APPLICATION_JSON));
        channel.createPayment("request", 1, 2, BigDecimal.ONE, "CNY", "test");
        channel.findByMerchantPaymentId("test", 1);
        channel.queryPayment("test", "trade");
        try (var parent = OutboundDeadline.start(Duration.ofSeconds(5))) {
            channel.requestRefund("request", 3, "test", "trade", BigDecimal.ONE, "CNY");
            channel.queryRefund("test", "refund");
        }
        assertThat(OutboundDeadline.remainingMillis(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        server.verify();
    }

    @Test
    void onlyAnAuthoritativeNotFoundAllowsTheCallerToTreatAChargeAsMissing() {
        var config = new PaymentChannelProperties();
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var factory = mock(OutboundHttpClientFactory.class);
        when(factory.restClient("payment-channel", config.getBaseUrl())).thenReturn(builder.build());
        var channel = new HttpPaymentChannelClient(factory, config);
        var lookup = requestTo("/v1/payments/test/merchant/1");
        server.expect(lookup).andRespond(withStatus(HttpStatus.NOT_FOUND));
        server.expect(lookup).andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE));
        assertThat(channel.findByMerchantPaymentId("test", 1)).isEmpty();
        assertThatThrownBy(() -> channel.findByMerchantPaymentId("test", 1)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.DOWNSTREAM_UNAVAILABLE));
        assertThat(OutboundDeadline.remainingMillis(Long.MAX_VALUE)).isEqualTo(Long.MAX_VALUE);
        server.verify();
    }

    @Test
    void bindsChannelTimeoutFromConfigurationAndRejectsZeroAtStartup() {
        var runner = new ApplicationContextRunner()
                .withUserConfiguration(ChannelConfig.class, HttpPaymentChannelClient.class)
                .withBean(OutboundHttpClientFactory.class, () -> mock(OutboundHttpClientFactory.class))
                .withPropertyValues("emall.payment.channel.mode=http");
        runner.withPropertyValues("emall.payment.channel.timeout=250ms").run(context -> {
            assertThat(context).hasSingleBean(HttpPaymentChannelClient.class);
            assertThat(context.getBean(PaymentChannelProperties.class).getTimeout()).isEqualTo(Duration.ofMillis(250));
        });
        runner.withPropertyValues("emall.payment.channel.timeout=0ms").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasRootCauseMessage("payment channel timeout must be positive");
        });
    }

    @TestConfiguration(proxyBeanMethods = false)
    @EnableConfigurationProperties(PaymentChannelProperties.class)
    static class ChannelConfig {
    }
}
