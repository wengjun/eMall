package com.emall.common.id;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.testsupport.RedisContractCache;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.core.StringRedisTemplate;

class RedisWorkerIdLeaseIT {
    @TempDir
    static Path work;
    @RegisterExtension
    static final RedisContractCache REDIS = new RedisContractCache(() -> work);

    @Test
    void preventsDuplicateWorkersAndReusesIdOnlyAfterLeaseCooldown() throws Exception {
        var connectionFactory = REDIS.openConnectionFactory();
        try {
            StringRedisTemplate redis = new StringRedisTemplate(connectionFactory);
            redis.afterPropertiesSet();
            assertThat(redis.hasKey("emall:id:worker:77")).isFalse();
            SnowflakeIdProperties properties = properties(77L);
            WorkerWindowAuthority authority = window -> true;
            RedisWorkerIdLease first = new RedisWorkerIdLease(redis, authority, properties);

            assertThatThrownBy(() -> new RedisWorkerIdLease(redis, authority, properties))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("already leased");
            first.close();
            assertThatThrownBy(() -> new RedisWorkerIdLease(redis, authority, properties))
                    .isInstanceOf(IllegalStateException.class).hasMessageContaining("already leased");

            Thread.sleep(properties.getLeaseTtl().plusMillis(300).toMillis());
            try (RedisWorkerIdLease replacement = new RedisWorkerIdLease(redis, authority, properties)) {
                assertThat(replacement.workerId()).isEqualTo(77L);
                new SnowflakeIdGenerator(replacement, 5L).nextId();
            }
        } finally {
            connectionFactory.destroy();
        }
    }

    private SnowflakeIdProperties properties(long workerId) {
        SnowflakeIdProperties properties = new SnowflakeIdProperties();
        properties.setWorkerId(workerId);
        properties.setLeaseTtl(Duration.ofSeconds(2));
        properties.setRenewInterval(Duration.ofMillis(500));
        return properties;
    }
}
