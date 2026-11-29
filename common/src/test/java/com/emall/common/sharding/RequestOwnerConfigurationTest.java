package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class RequestOwnerConfigurationTest {
    private final ApplicationContextRunner context =
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(ShardRoutingAutoConfiguration.class))
                    .withPropertyValues("spring.application.name=payment");

    @Test
    void invalidDirectoryBudgetsPreventStartup() {
        context.withPropertyValues("emall.sharding.route-directory.http.connect-timeout=2s")
                .run(ctx -> assertThat(ctx.getStartupFailure())
                        .hasRootCauseMessage("directory connect timeout exceeds the request budget"));
        context.withPropertyValues("emall.sharding.route-directory.http.maintenance-concurrency=64")
                .run(ctx -> assertThat(ctx.getStartupFailure())
                        .hasRootCauseMessage("invalid directory concurrency or response-byte budget"));
    }

    @Test
    void deploymentEnvironmentSelectsRemoteClientsAndBindsTheSameTransportLimits() {
        context.withBean(org.springframework.web.client.RestClient.Builder.class,
                org.springframework.web.client.RestClient::builder)
                .withInitializer(ctx -> ctx.getEnvironment().getPropertySources()
                        .addFirst(new org.springframework.core.env.SystemEnvironmentPropertySource(
                                "deployment-systemEnvironment",
                                java.util.Map.of("EMALL_SHARDING_ROUTE_DIRECTORY_ENDPOINT", "http://routing:8117",
                                        "EMALL_SHARDING_ROUTEDIRECTORY_HTTP_POINTCONCURRENCY", "7"))))
                .run(ctx -> {
                    assertThat(ctx.getBean(ShardRouteDirectory.class)).isInstanceOf(HttpShardRouteDirectory.class);
                    assertThat(ctx.getBean(VirtualShardPlacementProvider.class))
                            .isInstanceOf(HttpVirtualShardPlacementProvider.class);
                    assertThat(ctx.getBean(DirectoryHttpLimits.class).pointConcurrency()).isEqualTo(7);
                });
    }

    @Test
    void shortPaymentRetentionFailsDuringBindingInsteadOfAtCheckout() {
        context.withPropertyValues("emall.sharding.route-directory.retention.payment-request=90s")
                .run(ctx -> assertThat(ctx.getStartupFailure())
                        .hasRootCauseMessage("payment-request requires bounded retention longer than two minutes"));
        context.withPropertyValues("emall.sharding.route-directory.retention.payment-request=30d")
                .run(ctx -> assertThat(ctx).hasSingleBean(ShardRouteIndex.class));
    }
}
