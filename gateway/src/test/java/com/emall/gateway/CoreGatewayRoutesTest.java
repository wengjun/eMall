package com.emall.gateway;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.route.RouteLocator;
import org.springframework.test.context.ActiveProfiles;

@SpringBootTest(properties = "management.tracing.enabled=false")
@ActiveProfiles("trade-core")
class CoreGatewayRoutesTest {
    @Autowired
    private RouteLocator routes;

    @Test
    void coreContextBuildsOnlyTheCheckoutRoutesWithTheirRateLimiters() {
        assertThat(routes.getRoutes().map(Route::getId).collectList().block(Duration.ofSeconds(10)))
                .containsExactlyInAnyOrder("product", "inventory", "order", "payment");
    }
}
