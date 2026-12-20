package com.emall.common.integration;

import static org.assertj.core.api.Assertions.assertThat;

import com.emall.testsupport.RedisContractCache;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.StringRedisSerializer;

class RedisRuntimePrimitivesIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> work);

    @Test
    void shouldSupportCacheValuesAndRateLimitCounters() {
        var connectionFactory = REDIS.openConnectionFactory();
        try {
            RedisTemplate<String, String> redisTemplate = redisTemplate(connectionFactory);

            redisTemplate.opsForValue().set("cache:product:30001", "flagship-phone", Duration.ofSeconds(30));
            Long firstHit = redisTemplate.opsForValue().increment("rate:gateway:client-001");
            Long secondHit = redisTemplate.opsForValue().increment("rate:gateway:client-001");
            Boolean ttlApplied = redisTemplate.expire("rate:gateway:client-001", Duration.ofSeconds(1));

            assertThat(redisTemplate.opsForValue().get("cache:product:30001")).isEqualTo("flagship-phone");
            assertThat(firstHit).isEqualTo(1L);
            assertThat(secondHit).isEqualTo(2L);
            assertThat(ttlApplied).isTrue();
            assertThat(redisTemplate.getExpire("rate:gateway:client-001", TimeUnit.MILLISECONDS)).isBetween(1L, 1000L);
        } finally {
            connectionFactory.destroy();
        }
    }

    private RedisTemplate<String, String> redisTemplate(LettuceConnectionFactory connectionFactory) {
        RedisTemplate<String, String> redisTemplate = new RedisTemplate<>();
        redisTemplate.setConnectionFactory(connectionFactory);
        redisTemplate.setKeySerializer(StringRedisSerializer.UTF_8);
        redisTemplate.setValueSerializer(StringRedisSerializer.UTF_8);
        redisTemplate.afterPropertiesSet();
        return redisTemplate;
    }
}
