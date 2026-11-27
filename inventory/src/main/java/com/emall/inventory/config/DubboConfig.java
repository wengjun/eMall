package com.emall.inventory.config;

import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("!trade-core")
@EnableDubbo(scanBasePackages = "com.emall.inventory.rpc")
class DubboConfig {
}
