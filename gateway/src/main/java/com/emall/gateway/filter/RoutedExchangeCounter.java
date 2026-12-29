package com.emall.gateway.filter;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
final class RoutedExchangeCounter implements GlobalFilter, Ordered {
    private final LongAdder started = new LongAdder();
    private final LongAdder finished = new LongAdder();

    RoutedExchangeCounter(MeterRegistry registry) {
        String incarnation = UUID.randomUUID().toString();
        FunctionCounter.builder("emall.gateway.routed.started", started, LongAdder::doubleValue)
                .tag("incarnation", incarnation).register(registry);
        FunctionCounter.builder("emall.gateway.routed.finished", finished, LongAdder::doubleValue)
                .tag("incarnation", incarnation).register(registry);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return Mono.using(() -> {
            started.increment();
            return finished;
        }, ignored -> chain.filter(exchange), LongAdder::increment, true);
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 1;
    }
}
