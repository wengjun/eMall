package com.emall.common.sharding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import com.emall.common.api.ApiResponse;
import com.emall.common.exception.BusinessException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

class HttpVirtualShardPlacementProviderTest {
    private static final String TOKEN = "internal-token";

    @Test
    void permitsStaleReadsButFailsClosedForWritesAfterControlPlaneFailure() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        MutableClock clock = new MutableClock(Instant.parse("2026-07-15T10:00:00Z"));
        VirtualShardPlacement placement = placement("order", 42, ShardMigrationState.STABLE);
        server.expect(once(), requestTo("http://routing/internal/virtual-shards/verified/order/42"))
                .andExpect(header("X-Internal-Token", TOKEN))
                .andExpect(header(VerifiedShardDirectory.LAYOUT_HEADER,
                        ShardBaseLayout.capture(properties()).fingerprint()))
                .andRespond(withSuccess(reply(42, placement), MediaType.APPLICATION_JSON));
        server.expect(once(), requestTo("http://routing/internal/virtual-shards/verified/order/42"))
                .andRespond(withServerError());
        server.expect(once(), requestTo("http://routing/internal/virtual-shards/verified/order/42"))
                .andRespond(withServerError());
        HttpVirtualShardPlacementProvider provider = provider(builder, clock);

        assertThat(provider.resolve("order", 42, ShardAccessMode.WRITE)).isEqualTo(placement);
        clock.advance(Duration.ofSeconds(31));
        assertThat(provider.resolve("order", 42, ShardAccessMode.READ)).isEqualTo(placement);
        assertThatThrownBy(() -> provider.resolve("order", 42, ShardAccessMode.WRITE))
                .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
        server.verify();
    }

    @Test
    void frozenSourceAndDestinationDoNotBlockUnrelatedPhysicalScans() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var frozen = placement("order", 42, ShardMigrationState.CUTOVER_PENDING);
        var destination = new VirtualShardPlacement("order", 43, 2, 1, ShardMigrationState.STABLE,
                frozen.migrationTarget(), null, null, frozen.updatedAt());
        server.expect(requestTo("http://routing/internal/virtual-shards/verified/order"))
                .andRespond(withSuccess(reply(null, frozen, destination), MediaType.APPLICATION_JSON));
        var provider = provider(builder, Clock.systemUTC());
        var writable = provider.activePhysicalPlacements("order", "orders", ShardAccessMode.WRITE);
        assertThat(writable).isNotEmpty().extracting(p -> p.identity("orders"))
                .doesNotContain(frozen.primary().identity("orders"), frozen.migrationTarget().identity("orders"));
        assertThat(provider.activePhysicalPlacements("order", "orders", ShardAccessMode.READ))
                .extracting(p -> p.identity("orders"))
                .contains(frozen.primary().identity("orders"), frozen.migrationTarget().identity("orders"));
        server.verify();
    }

    @Test
    void preservesCutoverWriteFencingError() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        VirtualShardPlacement placement = placement("order", 42, ShardMigrationState.CUTOVER_PENDING);
        server.expect(requestTo("http://routing/internal/virtual-shards/verified/order/42"))
                .andRespond(withSuccess(reply(42, placement), MediaType.APPLICATION_JSON));
        HttpVirtualShardPlacementProvider provider =
                provider(builder, new MutableClock(Instant.parse("2026-07-15T10:00:00Z")));

        assertThatThrownBy(() -> provider.resolve("order", 42, ShardAccessMode.WRITE))
                .isInstanceOf(ShardWriteFencedException.class);
        assertThat(provider.resolve("order", 42, ShardAccessMode.READ)).isEqualTo(placement);
        server.verify();
    }

    private HttpVirtualShardPlacementProvider provider(RestClient.Builder builder, Clock clock) {
        return new HttpVirtualShardPlacementProvider(builder, "http://routing", TOKEN,
                new StaticVirtualShardPlacementProvider(properties()), Duration.ofSeconds(30), Duration.ofHours(1),
                () -> java.time.Duration.between(Instant.EPOCH, clock.instant()).toNanos());
    }

    private ShardRoutingProperties properties() {
        var properties = new ShardRoutingProperties();
        properties.setDatabasePrefix("emall_order");
        properties.setVirtualShardCount(4096);
        properties.setDatabaseShardCount(8);
        properties.setTables(Map.of("orders", new ShardRoutingProperties.TableRule("orders", 64)));
        return properties;
    }

    private VirtualShardPlacement placement(String namespace, int virtualShard, ShardMigrationState state) {
        PhysicalShardPlacement source =
                new PhysicalShardPlacement("emall_order_02", 2, "cn-east-1", "cell-a", Map.of("orders", "orders_05"));
        PhysicalShardPlacement target = state.migrationActive()
                ? new PhysicalShardPlacement("emall_order_10", 10, "cn-east-1", "cell-b", Map.of("orders", "orders_05"))
                : null;
        return new VirtualShardPlacement(namespace, virtualShard, 6L, 1L, state, source, target,
                state == ShardMigrationState.CUTOVER_PENDING ? Instant.parse("2026-07-15T10:01:00Z") : null,
                Instant.parse("2026-07-15T10:00:00Z"));
    }

    @Test
    void coldWriterRequiresPositiveProofEvenForAnUnmigratedShard() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        String url = "http://routing/internal/virtual-shards/verified/order/42";
        server.expect(requestTo(url)).andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                .withStatus(org.springframework.http.HttpStatus.NOT_FOUND));
        server.expect(requestTo(url)).andRespond(withSuccess(reply(41), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url)).andRespond(withSuccess(reply(42), MediaType.APPLICATION_JSON));
        var provider = provider(builder, Clock.systemUTC());
        for (int attempt = 0; attempt < 2; attempt++) {
            assertThatThrownBy(() -> provider.resolve("order", 42, ShardAccessMode.WRITE))
                    .isInstanceOf(BusinessException.class).hasMessageContaining("unavailable");
        }
        assertThat(provider.resolve("order", 42, ShardAccessMode.WRITE).mappingVersion()).isOne();
        server.verify();
    }

    @Test
    void missingOrForeignFingerprintCannotAuthorizeAColdPointOrScan() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var json = new ObjectMapper();
        for (var shard : new Integer[]{42, null}) {
            var endpoint = "http://routing/internal/virtual-shards/verified/order" + (shard == null ? "" : "/42");
            for (String bad : new String[]{"legacy", "wrong"}) {
                var body = (com.fasterxml.jackson.databind.node.ObjectNode) json.readTree(reply(shard));
                var view = (com.fasterxml.jackson.databind.node.ObjectNode) body.get("data");
                if (bad.equals("legacy")) {
                    view.remove("layoutSha256");
                } else {
                    view.put("layoutSha256", "0".repeat(64));
                }
                server.expect(requestTo(endpoint)).andRespond(withSuccess(body.toString(), MediaType.APPLICATION_JSON));
            }
        }
        var client = provider(builder, Clock.systemUTC());
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> client.resolve("order", 42, ShardAccessMode.WRITE))
                    .isInstanceOf(BusinessException.class);
        }
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> client.activePhysicalPlacements("order", "orders", ShardAccessMode.WRITE))
                    .isInstanceOf(BusinessException.class);
        }
        server.verify();
    }

    @Test
    void expiredInFlightDecisionCannotGrantAWritableLease() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var clock = new MutableClock(Instant.EPOCH);
        var answer = withSuccess(reply(42), MediaType.APPLICATION_JSON);
        server.expect(requestTo("http://routing/internal/virtual-shards/verified/order/42")).andRespond(request -> {
            clock.advance(Duration.ofSeconds(31));
            return answer.createResponse(request);
        });
        assertThatThrownBy(() -> provider(builder, clock).resolve("order", 42, ShardAccessMode.WRITE))
                .isInstanceOf(BusinessException.class);
        server.verify();
    }

    private String reply(Integer shard, VirtualShardPlacement... placements) throws Exception {
        return new ObjectMapper().findAndRegisterModules()
                .writeValueAsString(ApiResponse.ok(new VerifiedShardDirectory("order", 4096, shard,
                        ShardBaseLayout.capture(properties()).fingerprint(), java.util.List.of(placements))));
    }

    @Test
    void slowFailureCannotServeAStaleReadPastItsDeadline() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var clock = new MutableClock(Instant.EPOCH);
        String url = "http://routing/internal/virtual-shards/verified/order/42";
        server.expect(requestTo(url)).andRespond(withSuccess(reply(42), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url)).andRespond(request -> {
            clock.advance(Duration.ofHours(1));
            return withServerError().createResponse(request);
        });
        var client = provider(builder, clock);
        client.resolve("order", 42, ShardAccessMode.READ);
        clock.advance(Duration.ofMinutes(1));
        assertThatThrownBy(() -> client.resolve("order", 42, ShardAccessMode.READ))
                .isInstanceOf(BusinessException.class);
        server.verify();
    }

    @Test
    void latePointReplyCannotOverwriteAFenceAlreadyLearnedFromASnapshot() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var before = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        String base = "http://routing/internal/virtual-shards/verified/order";
        var old = withSuccess(reply(42), MediaType.APPLICATION_JSON);
        server.expect(requestTo(base + "/42")).andRespond(req -> {
            before.countDown();
            try {
                if (!release.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new java.io.IOException("timed out waiting for the frozen snapshot");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(e);
            }
            return old.createResponse(req);
        });
        var frozen = placement("order", 42, ShardMigrationState.CUTOVER_PENDING);
        server.expect(requestTo(base)).andRespond(withSuccess(reply(null, frozen), MediaType.APPLICATION_JSON));
        var client = provider(builder, Clock.systemUTC());
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var pending = worker.submit(() -> client.resolve("order", 42, ShardAccessMode.WRITE));
            assertThat(before.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThat(client.activePhysicalPlacements("order", "orders", ShardAccessMode.WRITE))
                    .extracting(p -> p.identity("orders")).doesNotContain(frozen.primary().identity("orders"));
            release.countDown();
            assertThatThrownBy(() -> pending.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> client.resolve("order", 42, ShardAccessMode.WRITE))
                    .isInstanceOf(ShardWriteFencedException.class);
            server.verify();
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void observedPointInvalidatesWritableScanAndSurvivesCacheEviction() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        String url = "http://routing/internal/virtual-shards/verified/order";
        var frozen = placement("order", 42, ShardMigrationState.CUTOVER_PENDING);
        server.expect(requestTo(url)).andRespond(withSuccess(reply(null), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url + "/42")).andRespond(withSuccess(reply(42, frozen), MediaType.APPLICATION_JSON));
        server.expect(requestTo(url)).andRespond(withSuccess(reply(null), MediaType.APPLICATION_JSON));
        var conflicting = placement("order", 42, ShardMigrationState.STABLE);
        server.expect(requestTo(url + "/42"))
                .andRespond(withSuccess(reply(42, conflicting), MediaType.APPLICATION_JSON));
        var client = provider(builder, Clock.systemUTC());
        assertThat(client.activePhysicalPlacements("order", "orders", ShardAccessMode.WRITE)).isNotEmpty();
        assertThat(client.resolve("order", 42, ShardAccessMode.READ)).isEqualTo(frozen);
        assertThatThrownBy(() -> client.activePhysicalPlacements("order", "orders", ShardAccessMode.WRITE))
                .isInstanceOf(BusinessException.class);
        client.invalidate("order", 42);
        assertThatThrownBy(() -> client.resolve("order", 42, ShardAccessMode.WRITE))
                .isInstanceOf(BusinessException.class);
        server.verify();
    }

    @Test
    void explicitLayoutDenialRevokesCachedReadsAndEarlierInFlightGrantsUntilFreshProof() throws Exception {
        var builder = RestClient.builder();
        var server = MockRestServiceServer.bindTo(builder).build();
        var arrived = new java.util.concurrent.CountDownLatch(1);
        var resume = new java.util.concurrent.CountDownLatch(1);
        String url = "http://routing/internal/virtual-shards/verified/order/";
        server.expect(requestTo(url + "42")).andRespond(withSuccess(reply(42), MediaType.APPLICATION_JSON));
        var delayed = withSuccess(reply(43), MediaType.APPLICATION_JSON);
        server.expect(requestTo(url + "43")).andRespond(req -> {
            arrived.countDown();
            try {
                if (!resume.await(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    throw new java.io.IOException("timed out waiting for layout denial");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new java.io.IOException(e);
            }
            return delayed.createResponse(req);
        });
        server.expect(requestTo(url + "44"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators
                        .withStatus(org.springframework.http.HttpStatus.CONFLICT));
        server.expect(requestTo(url + "42")).andRespond(withServerError());
        server.expect(requestTo(url + "42")).andRespond(withSuccess(reply(42), MediaType.APPLICATION_JSON));
        var client = provider(builder, Clock.systemUTC());
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            client.resolve("order", 42, ShardAccessMode.WRITE);
            var pending = worker.submit(() -> client.resolve("order", 43, ShardAccessMode.WRITE));
            assertThat(arrived.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> client.resolve("order", 44, ShardAccessMode.READ))
                    .isInstanceOf(BusinessException.class);
            resume.countDown();
            assertThatThrownBy(() -> pending.get(5, java.util.concurrent.TimeUnit.SECONDS))
                    .hasCauseInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> client.resolve("order", 42, ShardAccessMode.READ))
                    .isInstanceOf(BusinessException.class);
            assertThat(client.resolve("order", 42, ShardAccessMode.WRITE).mappingVersion()).isOne();
            server.verify();
        } finally {
            resume.countDown();
            worker.shutdownNow();
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
