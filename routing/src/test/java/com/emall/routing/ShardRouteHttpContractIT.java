package com.emall.routing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.common.sharding.HttpShardRouteDirectory;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.web.client.RestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "spring.datasource.url=jdbc:h2:mem:route_http;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE",
                "spring.datasource.username=sa", "spring.datasource.password=",
                "spring.datasource.driver-class-name=org.h2.Driver", "spring.flyway.enabled=true",
                "spring.cloud.nacos.discovery.enabled=false", "spring.cloud.nacos.config.enabled=false",
                "emall.security.auth.enabled=false", "emall.internal.operations-token=route-contract-token"})
class ShardRouteHttpContractIT {
    @LocalServerPort
    private int port;

    @Test
    void reservesAndPromotesThroughTheRealEndpointAndRejectsStaleRevisions() {
        String url = "http://localhost:" + port;
        String hash = "c".repeat(64);
        var client = new HttpShardRouteDirectory(RestClient.builder(), url, "route-contract-token");
        var unauthorized = new HttpShardRouteDirectory(RestClient.builder(), url, "invalid");
        Instant expiry = Instant.now().plusSeconds(120);
        assertThatThrownBy(() -> unauthorized.reserveIfAbsent("order-id", hash, 17, expiry))
                .isInstanceOf(BusinessException.class);
        assertThat(client.resolve("order-id", hash)).isEmpty();
        var held = client.reserveIfAbsent("order-id", hash, 17, expiry);
        assertThatThrownBy(() -> client.reserveIfAbsent("order-id", hash, 17, expiry)).isInstanceOfSatisfying(
                BusinessException.class, ex -> assertThat(ex.errorCode()).isEqualTo(ErrorCode.CONFLICT));
        var confirmed = client.changeExpiryIfCurrent(held, null).orElseThrow();
        assertThat(client.changeExpiryIfCurrent(held, held.createdAt())).isEmpty();
        assertThat(client.resolve("order-id", hash)).contains(confirmed);
        assertThat(client.changeExpiryIfCurrent(confirmed, confirmed.updatedAt())).isPresent();
        assertThat(client.resolve("order-id", hash)).isEmpty();
    }
}
