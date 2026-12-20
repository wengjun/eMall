package com.emall.order.messaging;

import java.io.IOException;
import java.util.List;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.listener.CommonContainerStoppingErrorHandler;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.listener.MessageListener;

final class PaymentBrokerListener {
    private PaymentBrokerListener() {
    }

    static KafkaProperties orderSettings() throws IOException {
        var environment = new StandardEnvironment();
        for (var source : new YamlPropertySourceLoader().load("order", new ClassPathResource("application.yml"))) {
            environment.getPropertySources().addLast(source);
        }
        return Binder.get(environment).bind("spring.kafka", KafkaProperties.class).get();
    }

    static AutoCloseable start(String bootstrap, String topic, String group, MessageListener<String, String> listener)
            throws IOException {
        var settings = orderSettings();
        settings.setBootstrapServers(List.of(bootstrap.split(",")));
        settings.getConsumer().setGroupId(group);
        var properties = settings.buildConsumerProperties(null);
        properties.put(ConsumerConfig.SESSION_TIMEOUT_MS_CONFIG, 10000);
        properties.put(ConsumerConfig.HEARTBEAT_INTERVAL_MS_CONFIG, 2000);
        var factory = new DefaultKafkaConsumerFactory<String, String>(properties);
        var containerSettings = new ContainerProperties(topic);
        containerSettings.setAckMode(settings.getListener().getAckMode());
        containerSettings.setMessageListener(listener);
        var container = new KafkaMessageListenerContainer<>(factory, containerSettings);
        container.setCommonErrorHandler(new CommonContainerStoppingErrorHandler());
        container.start();
        return container::stop;
    }
}
