package com.emall.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import reactor.core.publisher.Mono;

class RoutedExchangeCounterTest {
    @Test
    void countsEachSubscriptionThroughCompletionFailureOrCancellation() {
        var registry = new SimpleMeterRegistry();
        try {
            var filter = new RoutedExchangeCounter(registry);
            var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/products"));
            var open = filter.filter(exchange, ignored -> Mono.never());
            var started = registry.get("emall.gateway.routed.started").functionCounter();
            var finished = registry.get("emall.gateway.routed.finished").functionCounter();
            assertThat(started.getId().getTag("incarnation")).isNotBlank()
                    .isEqualTo(finished.getId().getTag("incarnation"));
            assertThat(started.count()).isZero();
            var first = open.subscribe();
            var second = open.subscribe();
            first.dispose();
            first.dispose();
            filter.filter(exchange, ignored -> Mono.empty()).block();
            assertThatThrownBy(
                    () -> filter.filter(exchange, ignored -> Mono.error(new IllegalStateException())).block())
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> filter.filter(exchange, ignored -> {
                throw new IllegalStateException();
            }).block()).isInstanceOf(IllegalStateException.class);
            assertThat(started.count()).isEqualTo(5);
            assertThat(finished.count()).isEqualTo(4);
            second.dispose();
            assertThat(finished.count()).isEqualTo(5);
        } finally {
            registry.close();
        }
    }
}
