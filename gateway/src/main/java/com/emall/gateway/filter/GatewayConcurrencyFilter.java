package com.emall.gateway.filter;

import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.core.Ordered;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

@Component
@EnableConfigurationProperties(GatewayConcurrencyFilter.Limits.class)
final class GatewayConcurrencyFilter implements GlobalFilter, Ordered {
    private final Semaphore pod;
    private final Counter podRejected;
    private final Duration requestTimeout;
    private final Map<String, RouteBudget> routes = new HashMap<>();

    @ConfigurationProperties("emall.gateway.concurrency")
    record Limits(@DefaultValue("256") int perPod, @DefaultValue("128") int perRoute,
            @DefaultValue("30s") Duration requestTimeout) {
        Limits {
            if (perRoute < 1 || perRoute > perPod) {
                throw new IllegalArgumentException("Gateway limits must satisfy 0 < perRoute <= perPod");
            }
            if (requestTimeout.compareTo(Duration.ofMillis(1)) < 0
                    || requestTimeout.compareTo(Duration.ofMinutes(5)) > 0) {
                throw new IllegalArgumentException("Gateway request timeout must be between 1 ms and 5 minutes");
            }
        }
    }

    @Autowired
    GatewayConcurrencyFilter(MeterRegistry registry, Limits limits) {
        this(registry, limits, AdaptiveRecoveryPolicy.standard(), Clock.systemUTC());
    }

    GatewayConcurrencyFilter(MeterRegistry registry, Limits limits, AdaptiveRecoveryPolicy policy, Clock clock) {
        pod = new Semaphore(limits.perPod());
        requestTimeout = limits.requestTimeout();
        podRejected = registry.counter("emall.gateway.admission.rejected", "scope", "pod", "route", "all");
        registry.gauge("emall.gateway.admission.available", pod, Semaphore::availablePermits);
        // Never allocate a limiter or a time series from a user-supplied path.
        for (var name : List.of("product", "inventory", "order", "payment", "other")) {
            var recovery = new AdaptiveRecoveryController(policy, clock);
            routes.put(name,
                    new RouteBudget(new Semaphore(limits.perRoute()), recovery,
                            registry.counter("emall.gateway.admission.rejected", "scope", "route", "route", name),
                            registry.counter("emall.gateway.admission.rejected", "scope", "recovery", "route", name)));
            registry.gauge("emall.gateway.recovery.ratio", List.of(Tag.of("route", name)), recovery,
                    AdaptiveRecoveryController::allowedTrafficRatio);
        }
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        return Mono.defer(() -> {
            Route route = exchange.getRequiredAttribute(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR);
            var budget = routes.getOrDefault(route.getId(), routes.get("other"));
            if (!budget.slots().tryAcquire()) {
                return reject(exchange, budget.full());
            }
            if (!pod.tryAcquire()) {
                budget.slots().release();
                return reject(exchange, podRejected);
            }
            var permit = budget.recovery().tryAcquire(false);
            if (permit == null) {
                release(budget);
                return reject(exchange, budget.open());
            }
            return Mono.using(() -> permit, p -> Mono.defer(() -> chain.filter(exchange))
                    .timeout(requestTimeout, Mono.error(() -> new ResponseStatusException(HttpStatus.GATEWAY_TIMEOUT)))
                    .doOnSuccess(unused -> record(p, exchange.getResponse().getStatusCode())).doOnError(error -> {
                        if (error instanceof ResponseStatusException status) {
                            record(p, status.getStatusCode());
                        } else {
                            p.complete(false);
                        }
                    }), p -> {
                        p.close();
                        release(budget);
                    }, true);
        });
    }

    private static void record(AdaptiveRecoveryController.Permit permit, HttpStatusCode status) {
        // Client errors and local rate limiting are not successful recovery probes.
        if (status == null || !status.is4xxClientError()) {
            permit.complete(status == null || !status.is5xxServerError());
        }
    }

    private void release(RouteBudget budget) {
        pod.release();
        budget.slots().release();
    }

    private static Mono<Void> reject(ServerWebExchange exchange, Counter counter) {
        counter.increment();
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatus.SERVICE_UNAVAILABLE);
        response.getHeaders().set(HttpHeaders.RETRY_AFTER, "1");
        return response.setComplete();
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    private record RouteBudget(Semaphore slots, AdaptiveRecoveryController recovery, Counter full, Counter open) {
    }
}
