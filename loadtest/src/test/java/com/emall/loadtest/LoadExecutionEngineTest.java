package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LoadExecutionEngineTest {
    @Test
    void shouldBoundInflightRequestsAndRejectExcessWorkWithoutRetainingFutures() throws Exception {
        Map<String, String> environment = LoadTestOptionsTest.environment();
        environment.put("EMALL_LOAD_RATE", "1000");
        environment.put("EMALL_LOAD_DURATION_MS", "2000");
        environment.put("EMALL_LOAD_MAX_INFLIGHT", "2");
        environment.put("EMALL_LOAD_BACKPRESSURE_TIMEOUT_MS", "1");
        environment.put("EMALL_LOAD_MAX_SCHEDULER_LAG_MS", "10000");
        LoadTestOptions options = LoadTestOptions.from(new String[0], environment);
        AtomicInteger inflight = new AtomicInteger();
        AtomicInteger peakInflight = new AtomicInteger();
        var gate = new CompletableFuture<RequestResult>();
        RequestDispatcher dispatcher = (sequence, stage) -> {
            int current = inflight.incrementAndGet();
            peakInflight.accumulateAndGet(current, Math::max);
            return gate.whenComplete((result, error) -> inflight.decrementAndGet());
        };
        var metrics = new StreamingLoadMetrics();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        WorkerReport report;
        try {
            var run = executor.submit(new LoadExecutionEngine(options, dispatcher, metrics)::execute);
            org.awaitility.Awaitility.await().atMost(10, TimeUnit.SECONDS)
                    .until(() -> metrics.snapshot().backpressureRejected() > 0);
            gate.complete(new RequestResult(true, 25_000L, 200, ""));
            report = run.get(10, TimeUnit.SECONDS);
        } finally {
            gate.completeExceptionally(new IllegalStateException("test finished"));
            executor.shutdownNow();
        }

        assertThat(peakInflight).hasValueLessThanOrEqualTo(2);
        assertThat(report.metrics().peakInflight()).isLessThanOrEqualTo(2);
        assertThat(report.metrics().backpressureRejected()).isPositive();
        assertThat(report.metrics().attempted())
                .isEqualTo(report.metrics().completed() + report.metrics().backpressureRejected());
    }
}
