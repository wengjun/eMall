package com.emall.order.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.exception.BusinessException;
import com.emall.testsupport.RedisContractCache;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;

class OrderSubmissionGuardIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> work);

    @Test
    void enforcesOneExpiringLimitAcrossIndependentInstances() throws Exception {
        var connectionFactory = REDIS.openConnectionFactory();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
            redis.afterPropertiesSet();
            Duration window = Duration.ofMillis(500);
            OrderSubmissionGuard first = new OrderSubmissionGuard(2, window, redis, true);
            OrderSubmissionGuard second = new OrderSubmissionGuard(2, window, redis, true);

            first.check(70001L);
            second.check(70001L);
            assertThatThrownBy(() -> first.check(70001L)).isInstanceOf(BusinessException.class)
                    .hasMessageContaining("too many order submissions");
            assertThat(redis.getExpire("emall:order:submission:{70001}")).isPositive();

            Thread.sleep(window.multipliedBy(2).plusMillis(200).toMillis());
            assertThatCode(() -> second.check(70001L)).doesNotThrowAnyException();
        } finally {
            connectionFactory.destroy();
        }
    }
}
