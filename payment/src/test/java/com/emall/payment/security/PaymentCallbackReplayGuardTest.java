package com.emall.payment.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.emall.common.exception.BusinessException;
import com.emall.payment.service.PaymentCallbackCommand;
import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class PaymentCallbackReplayGuardTest {
    private final ApplicationContextRunner runner =
            new ApplicationContextRunner().withBean(PaymentSecurityProperties.class, () -> {
                var properties = new PaymentSecurityProperties();
                properties.setReplayStoreFailClosed(true);
                return properties;
            }).withUserConfiguration(PaymentCallbackReplayGuard.class);
    private final PaymentCallbackCommand command =
            new PaymentCallbackCommand("mock", "reference", 1L, BigDecimal.ONE, Instant.now(), "nonce", "fixture");

    @Test
    void startsWithoutRedisAndPreservesFailClosedPolicy() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(PaymentCallbackReplayGuard.class);
            assertThatThrownBy(() -> context.getBean(PaymentCallbackReplayGuard.class).claim(command))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void selectsTheConstructorThatUsesTheSharedReplayStore() {
        var redis = mock(StringRedisTemplate.class);
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.setIfAbsent(any(), any(), any(Duration.class))).thenReturn(true);
        runner.withBean(StringRedisTemplate.class, () -> redis).run(context -> {
            assertThat(context).hasSingleBean(PaymentCallbackReplayGuard.class);
            context.getBean(PaymentCallbackReplayGuard.class).claim(command);
            verify(values).setIfAbsent(startsWith("emall:payment:callback-nonce:"), any(), any(Duration.class));
        });
    }
}
