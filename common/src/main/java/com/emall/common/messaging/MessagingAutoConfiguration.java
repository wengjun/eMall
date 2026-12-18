package com.emall.common.messaging;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.emall.common.event.EventContractException;
import org.apache.kafka.common.TopicPartition;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.CommonErrorHandler;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

@AutoConfiguration(afterName = {"com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration",
        "org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration"})
@ConditionalOnClass(ProcessedMessageRecordMapper.class)
@Import(MessagingAutoConfiguration.MessagingMapperScanConfiguration.class)
public class MessagingAutoConfiguration {
    @Bean
    @ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
    @ConditionalOnMissingBean
    ProcessedMessageRepository inMemoryProcessedMessageRepository() {
        return new InMemoryProcessedMessageRepository();
    }

    @Bean
    @ConditionalOnProperty(name = "emall.storage", havingValue = "memory")
    @ConditionalOnMissingBean
    AggregateVersionGuard inMemoryAggregateVersionGuard() {
        return new InMemoryAggregateVersionGuard();
    }

    @Bean
    @ConditionalOnBean(KafkaTemplate.class)
    @ConditionalOnMissingBean(CommonErrorHandler.class)
    CommonErrorHandler databaseRetryAwareKafkaErrorHandler(KafkaTemplate<Object, Object> kafkaTemplate) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(kafkaTemplate,
                (record, exception) -> new TopicPartition(record.topic() + ".dlt", record.partition()));
        recoverer.setFailIfSendResultIsError(true);
        DefaultErrorHandler errorHandler = new DefaultErrorHandler(recoverer, new FixedBackOff(1000L, Long.MAX_VALUE));
        errorHandler.addNotRetryableExceptions(DeadMessageException.class, EventContractException.class,
                JsonProcessingException.class);
        errorHandler.setCommitRecovered(true);
        errorHandler.setAckAfterHandle(true);
        return errorHandler;
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnBean(SqlSessionFactory.class)
    @ConditionalOnProperty(name = "emall.storage", havingValue = "jdbc", matchIfMissing = true)
    @MapperScan(basePackages = "com.emall.common.messaging", annotationClass = Mapper.class)
    static class MessagingMapperScanConfiguration {
        @Bean
        @ConditionalOnMissingBean
        ProcessedMessageRepository mybatisPlusProcessedMessageRepository(ProcessedMessageRecordMapper mapper) {
            return new MybatisPlusProcessedMessageRepositorySupport(mapper) {
            };
        }

        @Bean
        @ConditionalOnMissingBean
        AggregateVersionGuard mybatisPlusAggregateVersionGuard(AggregateVersionRecordMapper mapper) {
            return new MybatisPlusAggregateVersionGuard(mapper);
        }
    }
}
