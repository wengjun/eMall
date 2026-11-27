package com.emall.order.config;

import com.emall.common.web.OutboundHttpClientFactory;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.order.service.OrderSubmissionGuard;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.client.RestClient;

@Configuration
public class OrderConfig {
    @Bean
    RestClient inventoryRestClient(OutboundHttpClientFactory httpClientFactory,
            @Value("${emall.downstream.inventory-url}") String inventoryUrl) {
        return httpClientFactory.restClientWithIdempotentPost("inventory", inventoryUrl, "/api/inventory/reservations");
    }

    @Bean
    RestClient productRestClient(OutboundHttpClientFactory httpClientFactory,
            @Value("${emall.downstream.product-url}") String productUrl) {
        return httpClientFactory.restClient("product", productUrl);
    }

    @Bean
    AdaptiveRecoveryController inventoryRecoveryController() {
        return new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard());
    }

    @Bean
    OrderSubmissionGuard orderSubmissionGuard(StringRedisTemplate redisTemplate,
            @Value("${emall.capacity.order.max-submissions-per-user-per-minute:60}") int maxRequests,
            @Value("${emall.capacity.order.submission-window:1m}") Duration window,
            @Value("${emall.capacity.order.fail-closed:false}") boolean failClosed) {
        return new OrderSubmissionGuard(maxRequests, window, redisTemplate, failClosed);
    }
}
