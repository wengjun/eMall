package com.emall.payment.channel;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.web.OutboundClientException;
import com.emall.common.web.OutboundDeadline;
import com.emall.common.web.OutboundHttpClientFactory;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Supplier;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
@ConditionalOnProperty(name = "emall.payment.channel.mode", havingValue = "http")
public class HttpPaymentChannelClient implements PaymentChannelClient {
    private final RestClient restClient;
    private final PaymentChannelProperties properties;
    private final Duration timeout;

    public HttpPaymentChannelClient(OutboundHttpClientFactory clientFactory, PaymentChannelProperties properties) {
        this.timeout = properties.getTimeout();
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("payment channel timeout must be positive");
        }
        this.restClient = clientFactory.restClient("payment-channel", properties.getBaseUrl());
        this.properties = properties;
    }

    @Override
    public Optional<ChannelPaymentResult> findByMerchantPaymentId(String channel, long paymentId) {
        return withinBudget(() -> {
            try {
                return Optional.of(
                        requireResponse(restClient.get().uri("/v1/payments/{channel}/merchant/{id}", channel, paymentId)
                                .header("X-Channel-Api-Key", properties.getApiKey()).retrieve()
                                .body(ChannelPaymentResult.class)));
            } catch (HttpClientErrorException.NotFound ex) {
                return Optional.empty();
            }
        });
    }

    @Override
    public ChannelPaymentResult createPayment(String requestId, long paymentId, long orderId, BigDecimal amount,
            String currency, String channel) {
        return post("/v1/payments", "pay-" + paymentId,
                new CreatePaymentRequest(requestId, paymentId, orderId, amount, currency, channel),
                ChannelPaymentResult.class);
    }

    @Override
    public ChannelPaymentResult queryPayment(String channel, String channelTradeNo) {
        return get("/v1/payments/{channel}/{tradeNo}", ChannelPaymentResult.class, channel, channelTradeNo);
    }

    @Override
    public ChannelRefundResult requestRefund(String requestId, long refundId, String channel, String channelTradeNo,
            BigDecimal amount, String currency) {
        return post("/v1/refunds", "refund-" + refundId,
                new RefundRequest(requestId, refundId, channel, channelTradeNo, amount, currency),
                ChannelRefundResult.class);
    }

    @Override
    public ChannelRefundResult queryRefund(String channel, String channelRefundNo) {
        return get("/v1/refunds/{channel}/{refundNo}", ChannelRefundResult.class, channel, channelRefundNo);
    }

    private <T> T post(String path, String idempotencyKey, Object request, Class<T> responseType) {
        return withinBudget(
                () -> requireResponse(restClient.post().uri(path).header("X-Channel-Api-Key", properties.getApiKey())
                        .header("Idempotency-Key", idempotencyKey).body(request).retrieve().body(responseType)));
    }

    private <T> T get(String path, Class<T> responseType, Object... variables) {
        return withinBudget(() -> requireResponse(restClient.get().uri(path, variables)
                .header("X-Channel-Api-Key", properties.getApiKey()).retrieve().body(responseType)));
    }

    private <T> T requireResponse(T response) {
        if (response == null) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "payment channel returned an empty response");
        }
        return response;
    }

    private <T> T withinBudget(Supplier<T> operation) {
        try (var ignored = OutboundDeadline.start(timeout)) {
            return operation.get();
        } catch (OutboundClientException ex) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "payment channel request failed: " + ex.category());
        } catch (RestClientException ex) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE,
                    "payment channel request failed: " + ex.getClass().getSimpleName());
        }
    }

    private record CreatePaymentRequest(String requestId, long paymentId, long orderId, BigDecimal amount,
            String currency, String channel) {
    }

    private record RefundRequest(String requestId, long refundId, String channel, String channelTradeNo,
            BigDecimal amount, String currency) {
    }
}
