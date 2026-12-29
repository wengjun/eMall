package com.emall.gateway.filter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;

class GatewayConcurrencyFilterTest {
    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void chartLimitsBindAndInvalidBudgetsFailClosed() {
        var env = new StandardEnvironment();
        env.getPropertySources().replace("systemEnvironment", new SystemEnvironmentPropertySource("systemEnvironment",
                Map.of("EMALL_GATEWAY_CONCURRENCY_PERPOD", "9", "EMALL_GATEWAY_CONCURRENCY_PERROUTE", "4")));
        assertThat(Binder.get(env).bind("emall.gateway.concurrency", GatewayConcurrencyFilter.Limits.class).get())
                .isEqualTo(new GatewayConcurrencyFilter.Limits(9, 4, Duration.ofSeconds(30)));
        assertThatThrownBy(() -> new GatewayConcurrencyFilter.Limits(1, 2, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayConcurrencyFilter.Limits(1, 0, Duration.ofSeconds(30)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new GatewayConcurrencyFilter.Limits(1, 1, Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void boundsSubscriptionsAcrossRoutesAndReturnsEverySlotExactlyOnce() {
        var filter = new GatewayConcurrencyFilter(registry,
                new GatewayConcurrencyFilter.Limits(2, 1, Duration.ofSeconds(30)));
        var first = filter.filter(exchange("order"), e -> Mono.never()).subscribe();
        rejected(filter, "order");
        var second = filter.filter(exchange("inventory"), e -> Mono.never()).subscribe();
        rejected(filter, "payment");
        first.dispose();
        first.dispose();
        assertThatThrownBy(() -> filter.filter(exchange("order"), e -> {
            throw new IllegalStateException();
        }).block()).isInstanceOf(IllegalStateException.class);
        assertThat(registry.get("emall.gateway.admission.available").gauge().value()).isOne();
        second.dispose();
        assertThat(registry.get("emall.gateway.admission.available").gauge().value()).isEqualTo(2);
        assertThat(registry.get("emall.gateway.admission.rejected").tag("scope", "pod").counter().count()).isOne();
    }

    @Test
    void errorsOpenOnlyTheFailingRouteAndCanceledProbesCannotRestoreTraffic() {
        var clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.EPOCH);
        var policy = new AdaptiveRecoveryPolicy(1, 2, Duration.ofSeconds(1), 0.5, 0.5, 4, 8, Duration.ofSeconds(1),
                Duration.ofSeconds(5));
        var filter = new GatewayConcurrencyFilter(registry,
                new GatewayConcurrencyFilter.Limits(8, 4, Duration.ofSeconds(30)), policy, clock);
        var ratio = registry.get("emall.gateway.recovery.ratio").tag("route", "order").gauge();
        filter.filter(exchange("order"), e -> {
            e.getResponse().setStatusCode(HttpStatus.BAD_GATEWAY);
            return Mono.empty();
        }).block();
        rejected(filter, "order");
        filter.filter(exchange("product"), e -> Mono.empty()).block();
        assertThat(ratio.value()).isZero();
        when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(1));
        var probe = filter.filter(exchange("order"), e -> Mono.never()).subscribe();
        rejected(filter, "order");
        probe.dispose();
        assertThatThrownBy(() -> filter
                .filter(exchange("order"), e -> Mono.error(new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS)))
                .block()).isInstanceOf(ResponseStatusException.class);
        for (int i = 2; i <= 4; i++) {
            when(clock.instant()).thenReturn(Instant.EPOCH.plusSeconds(i));
            filter.filter(exchange("order"), e -> Mono.empty()).block();
            assertThat(ratio.value()).isEqualTo(i == 2 ? 0.5 : 1);
        }
        assertThat(registry.get("emall.gateway.admission.available").gauge().value()).isEqualTo(8);
    }

    @Test
    void timeoutsCancelTheDownstreamAndFreeThePodBeforeTheCallerRetries() {
        var limits = new GatewayConcurrencyFilter.Limits(1, 1, Duration.ofMillis(100));
        var policy = new AdaptiveRecoveryPolicy(1, 2, Duration.ofSeconds(30), 0.5, 0.5, 4, 8, Duration.ofSeconds(1),
                Duration.ofSeconds(5));
        var filter = new GatewayConcurrencyFilter(registry, limits, policy, Clock.systemUTC());
        var canceled = new java.util.concurrent.atomic.AtomicBoolean();
        assertThatThrownBy(
                () -> filter.filter(exchange("order"), e -> Mono.<Void>never().doOnCancel(() -> canceled.set(true)))
                        .block(Duration.ofSeconds(5)))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.GATEWAY_TIMEOUT));
        assertThat(canceled).isTrue();
        rejected(filter, "order");
        filter.filter(exchange("payment"), e -> Mono.empty()).block();
        assertThat(registry.get("emall.gateway.admission.available").gauge().value()).isOne();
    }

    @Test
    void concurrentArrivalsCannotOverbookTheRoute() throws Exception {
        var filter = new GatewayConcurrencyFilter(registry,
                new GatewayConcurrencyFilter.Limits(8, 4, Duration.ofSeconds(30)));
        var held = new java.util.concurrent.ConcurrentLinkedQueue<reactor.core.Disposable>();
        var entered = new java.util.concurrent.atomic.AtomicInteger();
        var start = new java.util.concurrent.CountDownLatch(1);
        var workers = java.util.concurrent.Executors.newFixedThreadPool(16);
        try {
            var tasks = new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for (int i = 0; i < 64; i++) {
                tasks.add(workers.submit(() -> {
                    start.await();
                    held.add(filter.filter(exchange("order"), e -> {
                        entered.incrementAndGet();
                        return Mono.never();
                    }).subscribe());
                    return null;
                }));
            }
            start.countDown();
            for (var task : tasks) {
                task.get(10, java.util.concurrent.TimeUnit.SECONDS);
            }
            assertThat(entered).hasValue(4);
            assertThat(registry.get("emall.gateway.admission.rejected").tags("scope", "route", "route", "order")
                    .counter().count()).isEqualTo(60);
        } finally {
            workers.shutdownNow();
            held.forEach(reactor.core.Disposable::dispose);
        }
        assertThat(registry.get("emall.gateway.admission.available").gauge().value()).isEqualTo(8);
    }

    private void rejected(GatewayConcurrencyFilter filter, String id) {
        var request = exchange(id);
        filter.filter(request, e -> Mono.error(new AssertionError("Unexpected downstream call"))).block();
        assertThat(request.getResponse().getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
    }

    private MockServerWebExchange exchange(String id) {
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/test"));
        var route = Route.async().id(id).uri("http://localhost").predicate(e -> true).build();
        exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR, route);
        return exchange;
    }
}
