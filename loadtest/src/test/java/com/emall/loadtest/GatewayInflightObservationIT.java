package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class GatewayInflightObservationIT {
    @Test
    void bracketsOneCommonCutAndDoesNotSumDisjointPeaks() throws Exception {
        var starts = new AtomicInteger();
        try (var a = new Pod(starts, 22, 19); var b = new Pod(starts, 14, 23)) {
            var sample = new GatewayInflightObservation().observe("bracket-test", List.of(a.origin(), b.origin()));
            assertThat(sample.routedHttpInflightLowerBound()).isEqualTo(3);
            assertThat(sample.pods()).extracting(GatewayInflightObservation.Pod::lowerBound).containsExactly(3L, 0L);
            assertThat(starts).hasValue(2);
        }
    }

    @Test
    void refusesDuplicatePodsRestartsAndUnavailableMetricsInsteadOfEmittingPartialEvidence() throws Exception {
        var starts = new AtomicInteger();
        try (var a = new Pod(starts, 9, 3); var b = new Pod(starts, 8, 4)) {
            var observer = new GatewayInflightObservation();
            assertThatThrownBy(() -> observer.observe("duplicate", List.of(a.origin(), a.origin())))
                    .isInstanceOf(IOException.class).hasMessageContaining("more than once");
            b.finishedId = UUID.randomUUID();
            assertThatThrownBy(() -> observer.observe("restart", List.of(a.origin(), b.origin())))
                    .isInstanceOf(IOException.class).hasMessageContaining("restarted");
            b.unavailable = true;
            assertThatThrownBy(() -> observer.observe("missing", List.of(a.origin(), b.origin())))
                    .isInstanceOf(IOException.class).hasMessageContaining("503");
        }
    }

    private static final class Pod implements AutoCloseable {
        private final HttpServer server;
        private final UUID id = UUID.randomUUID();
        private volatile UUID finishedId = id;
        private volatile boolean unavailable;

        Pod(AtomicInteger starts, long started, long finished) throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/actuator/metrics/", exchange -> {
                try (exchange) {
                    String metric = exchange.getRequestURI().getPath().substring("/actuator/metrics/".length());
                    boolean first = metric.equals("emall.gateway.routed.started");
                    if (first) {
                        starts.incrementAndGet();
                    } else if (starts.get() < 2 || !metric.equals("emall.gateway.routed.finished")) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    String json = """
                            {"name":"%s","measurements":[{"statistic":"COUNT","value":%d}],
                             "availableTags":[{"tag":"incarnation","values":["%s"]}]}
                            """.formatted(metric, first ? started : finished, first ? id : finishedId);
                    byte[] body = json.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(unavailable ? 503 : 200, 0);
                    exchange.getResponseBody().write(body);
                }
            });
            server.start();
        }

        URI origin() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
