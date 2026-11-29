package com.emall.testsupport;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.metrics.BusinessMetrics;
import com.emall.common.sharding.InMemoryShardRouteDirectory;
import com.emall.common.sharding.ShardRouteDirectoryProperties;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingAutoConfiguration;
import com.emall.common.sharding.ShardRoutingProperties;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

public final class StaleRouteHint {
    private StaleRouteHint() {
    }

    public static ShardRouteIndex withCachedOwner(long cachedOwner) {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(anyString())).thenReturn(Long.toString(cachedOwner));
        var beans = new DefaultListableBeanFactory();
        beans.registerSingleton("testRedis", redis);
        var config = new ShardRoutingProperties();
        config.setEnabled(true);
        return new ShardRoutingAutoConfiguration().shardRouteIndex(config,
                beans.getBeanProvider(StringRedisTemplate.class), new InMemoryShardRouteDirectory(),
                new ShardRouteDirectoryProperties(), beans.getBeanProvider(BusinessMetrics.class),
                new StandardEnvironment());
    }
}
