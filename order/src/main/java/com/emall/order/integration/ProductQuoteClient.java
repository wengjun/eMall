package com.emall.order.integration;

import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.emall.common.api.ApiResponse;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.rpc.PriceQuoteView;
import java.math.BigDecimal;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Service
public class ProductQuoteClient {
    private static final ParameterizedTypeReference<ApiResponse<PriceQuoteView>> RESPONSE =
            new ParameterizedTypeReference<>() {
            };
    private final RestClient productRestClient;

    public ProductQuoteClient(RestClient productRestClient) {
        this.productRestClient = productRestClient;
    }

    @SentinelResource(value = "order.product.quote", blockHandler = "blockQuote", fallback = "fallbackQuote")
    public PriceQuoteView quote(long skuId, int quantity) {
        ApiResponse<PriceQuoteView> response;
        try {
            response = productRestClient.get().uri("/api/products/{skuId}/quote?quantity={quantity}", skuId, quantity)
                    .retrieve()
                    .onStatus(status -> status.value() == 400 || status.value() == 404 || status.value() == 409,
                            (request, result) -> {
                                throw new BusinessException(ErrorCode.CONFLICT, "product is not available for sale");
                            })
                    .body(RESPONSE);
        } catch (RestClientException ex) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "product quote unavailable");
        }
        PriceQuoteView quote = response != null && response.success() ? response.data() : null;
        if (quote == null || quote.skuId() != skuId || quantity <= 0 || quote.quantity() != quantity
                || quote.unitPrice() == null || quote.unitPrice().signum() <= 0 || quote.subtotal() == null
                || quote.unitPrice().multiply(BigDecimal.valueOf(quantity)).compareTo(quote.subtotal()) != 0
                || quote.quotedAt() == null || quote.priceVersion() <= 0 || !"CNY".equals(quote.currency())) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "invalid product quote");
        }
        return quote;
    }

    public PriceQuoteView fallbackQuote(long skuId, int quantity, Throwable error) {
        if (error instanceof BusinessException business) {
            throw business;
        }
        throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "product quote unavailable");
    }

    public PriceQuoteView blockQuote(long skuId, int quantity, BlockException error) {
        throw new BusinessException(ErrorCode.SYSTEM_BUSY, "product quote throttled");
    }
}
