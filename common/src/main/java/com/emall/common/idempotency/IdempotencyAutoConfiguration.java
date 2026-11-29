package com.emall.common.idempotency;

import java.time.Clock;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

@AutoConfiguration(afterName = "com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration")
@EnableConfigurationProperties(IdempotencyProperties.class)
@ConditionalOnClass(IdempotencyRecordMapper.class)
@Import(IdempotencyAutoConfiguration.IdempotencyMapperScanConfiguration.class)
public class IdempotencyAutoConfiguration {
    @Bean
    @ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
    @ConditionalOnMissingBean
    IdempotencyRepository inMemoryIdempotencyRepository() {
        return new InMemoryIdempotencyRepository();
    }

    @Bean
    @ConditionalOnBean(IdempotencyRepository.class)
    @ConditionalOnMissingBean
    IdempotencyService idempotencyService(IdempotencyRepository repository, IdempotencyProperties properties,
            Clock clock) {
        return new IdempotencyService(repository, clock, properties.getProcessingTtl(), properties.getRecordTtl());
    }

    @Bean
    @ConditionalOnMissingBean
    Clock idempotencyClock() {
        return Clock.systemUTC();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(SqlSessionFactory.class)
    @ConditionalOnProperty(name = "emall.storage", havingValue = "jdbc", matchIfMissing = true)
    @MapperScan(basePackages = "com.emall.common.idempotency", annotationClass = Mapper.class)
    static class IdempotencyMapperScanConfiguration {
        @Bean
        @ConditionalOnMissingBean
        IdempotencyRepository mybatisPlusIdempotencyRepository(IdempotencyRecordMapper mapper) {
            return new MybatisPlusIdempotencyRepositorySupport(mapper) {
            };
        }
    }
}
