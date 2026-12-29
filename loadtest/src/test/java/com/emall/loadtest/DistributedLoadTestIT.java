package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class DistributedLoadTestIT {
    @TempDir
    Path reportDirectory;

    @Test
    void coordinatorChecksRawSpikeCountersAgainstEveryWorkerWindowAndGeneratorLimits() throws Exception {
        var store = new LoadTestReportStore(reportDirectory);
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        for (int index = 0; index < 2; index++) {
            var worker = CapacityReportAggregatorTest.worker(index, 2, 1000);
            com.fasterxml.jackson.databind.node.ObjectNode node = json.valueToTree(worker);
            node.put("pattern", "spike");
            ((com.fasterxml.jackson.databind.node.ObjectNode) node.withArray("stages").get(0)).put("name", "spike");
            store.writeWorker(json.treeToValue(node, WorkerReport.class));
        }
        var env = LoadTestOptionsTest.environment();
        env.put("EMALL_LOAD_RUN_ID", "aggregate-test");
        env.put("EMALL_LOAD_TARGET_HTTP_INFLIGHT", "2");
        var coordinator = new CapacityReportCoordinator(LoadTestOptions.from(new String[0], env), store);
        var path = reportDirectory.resolve("aggregate-test.inflight.json");
        var a = new GatewayInflightObservation.Pod(UUID.randomUUID(), 19, 18, 1);
        var b = new GatewayInflightObservation.Pod(UUID.randomUUID(), 5, 4, 1);
        var cut = "2026-01-01T00:00:00.200Z";
        var valid = new GatewayInflightObservation.Sample("aggregate-test", cut, 2, List.of(a, b));
        assertThat(coordinator.aggregate().evidence().reasons()).anyMatch(s -> s.contains("Missing or oversized"));
        json.writeValue(path.toFile(), valid);
        var evidence = coordinator.aggregate().evidence();
        assertThat(evidence.spikeInflightLowerBounds()).containsEntry("aggregate-test", 2L);
        assertThat(evidence.targetHttpInflight()).isEqualTo(2);
        assertThat(evidence.httpInflightTargetMet()).as("A single spike is not repeatable evidence").isFalse();
        for (var invalid : List.of(new GatewayInflightObservation.Sample("other", cut, 2, valid.pods()),
                new GatewayInflightObservation.Sample(valid.runId(), cut, 1, valid.pods()),
                new GatewayInflightObservation.Sample(valid.runId(), cut, 2, List.of(a, a)),
                new GatewayInflightObservation.Sample(valid.runId(), "2026-01-01T00:00:00.199Z", 2, valid.pods()),
                new GatewayInflightObservation.Sample(valid.runId(), "2026-01-01T00:00:00.400Z", 2, valid.pods()),
                new GatewayInflightObservation.Sample(valid.runId(), "2026-01-01T00:00:01Z", 2, valid.pods()),
                new GatewayInflightObservation.Sample(valid.runId(), cut, 2,
                        List.of(new GatewayInflightObservation.Pod(a.incarnation(), 5, 4, 2))),
                new GatewayInflightObservation.Sample(valid.runId(), cut, 3,
                        List.of(new GatewayInflightObservation.Pod(a.incarnation(), 8, 5, 3))))) {
            json.writeValue(path.toFile(), invalid);
            var result = coordinator.aggregate().evidence();
            assertThat(result.spikeInflightLowerBounds()).isEmpty();
            assertThat(result.status()).isEqualTo("UNVERIFIED");
        }
        Files.writeString(path, json.writeValueAsString(valid) + "{}");
        assertThat(coordinator.aggregate().evidence().reasons()).anyMatch(s -> s.contains("Invalid gateway"));
        var workers = store.readWorkers();
        com.fasterxml.jackson.databind.node.ObjectNode second = json.valueToTree(workers.get(1));
        second.put("startedAt", "2026-01-01T00:00:00.050Z");
        var delayed = json.treeToValue(second, WorkerReport.class);
        assertThatThrownBy(() -> valid.verifiedBound(valid.runId(), List.of(workers.get(0), delayed)))
                .hasMessageContaining("common worker spike window");
        second.put("startedAt", workers.get(0).startedAt()).put("durationMillis", 5000);
        second.put("finishedAt", "2026-01-01T00:00:05Z");
        var draining = json.treeToValue(second, WorkerReport.class);
        assertThat(draining.coversSpike(java.time.Instant.parse(cut))).isTrue();
        assertThat(draining.coversSpike(java.time.Instant.parse("2026-01-01T00:00:01Z"))).isFalse();
        second.remove("scheduledDurationMillis");
        assertThat(json.treeToValue(second, WorkerReport.class).coversSpike(java.time.Instant.parse(cut))).isFalse();
    }

    @Test
    void coordinatorPersistsButDoesNotCertifyTimeSkewedWorkerFiles() throws Exception {
        var store = new LoadTestReportStore(reportDirectory);
        store.writeWorker(CapacityReportAggregatorTest.worker(0, 2, 1000));
        store.writeWorker(
                CapacityReportAggregatorTest.worker(1, 2, 1000, "2026-01-01T00:00:04Z", "2026-01-01T00:00:05Z"));
        var env = LoadTestOptionsTest.environment();
        env.put("EMALL_LOAD_RUN_ID", "aggregate-test");
        env.put("EMALL_LOAD_REQUIRE_VERIFIED_EVIDENCE", "true");
        var coordinator = new CapacityReportCoordinator(LoadTestOptions.from(new String[0], env), store);
        assertThatThrownBy(coordinator::aggregate).hasMessageContaining("capacity evidence gate failed");
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var result = mapper.readValue(reportDirectory.resolve("aggregate-test.capacity.json").toFile(),
                CapacityReport.class);
        assertThat(result.schemaVersion()).isEqualTo(CapacityReport.CURRENT_SCHEMA);
        assertThat(result.metrics().measuredQps()).isEqualTo(0.4);
        assertThat(result.reasons()).anyMatch(reason -> reason.contains("measurement windows"));
        assertThat(mapper.readTree(reportDirectory.resolve("capacity-evidence.json").toFile()).get("status").asText())
                .isEqualTo("UNVERIFIED");
    }

    @Test
    void shouldDriveRealHttpTrafficWithBoundedInflightAndPersistReport() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService serverExecutor = Executors.newFixedThreadPool(4);
        server.setExecutor(serverExecutor);
        server.createContext("/", this::success);
        server.start();
        try {
            Map<String, String> environment = LoadTestOptionsTest.environment();
            environment.put("EMALL_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort());
            environment.put("EMALL_LOAD_SCENARIO", "read-heavy");
            environment.put("EMALL_LOAD_RATE", "20");
            environment.put("EMALL_LOAD_DURATION_MS", "1000");
            environment.put("EMALL_LOAD_MAX_INFLIGHT", "8");
            environment.put("EMALL_LOAD_BACKPRESSURE_TIMEOUT_MS", "1000");
            environment.put("EMALL_LOAD_MAX_SCHEDULER_LAG_MS", "10000");
            environment.put("EMALL_LOAD_REPORT_DIR", reportDirectory.toString());
            LoadTestOptions options = LoadTestOptions.from(new String[0], environment);

            WorkerReport worker;
            try (CheckoutHttpRequestDispatcher dispatcher = new CheckoutHttpRequestDispatcher(options)) {
                worker = new LoadExecutionEngine(options, dispatcher).execute();
            }
            LoadTestReportStore store = new LoadTestReportStore(reportDirectory);
            store.writeWorker(worker);
            CapacityReport capacity = new CapacityReportAggregator().aggregate(store.readWorkers());
            store.writeCapacity(capacity);

            assertThat(worker.metrics().success()).isGreaterThan(5L);
            assertThat(worker.metrics().failed()).isZero();
            assertThat(worker.metrics().peakInflight()).isLessThanOrEqualTo(8);
            assertThat(capacity.workerSetComplete()).isTrue();
            if (worker.generator().bottleneck()) {
                assertThat(worker.generator().reasons()).isNotEmpty();
                assertThat(capacity.reasons()).contains("load generator was a bottleneck");
                assertThat(capacity.status()).isEqualTo("INVALID");
            } else {
                assertThat(capacity.status()).isEqualTo("BASELINE_ONLY");
            }
            assertThat(reportDirectory.resolve("test-run.capacity.json")).exists();
        } finally {
            server.stop(0);
            serverExecutor.shutdownNow();
        }
    }

    private void success(HttpExchange exchange) throws IOException {
        byte[] body = "{\"data\":{}}".getBytes(StandardCharsets.UTF_8);
        exchange.getRequestBody().readAllBytes();
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
