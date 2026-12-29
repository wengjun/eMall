package com.emall.loadtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;

final class GatewayInflightObservation {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration ROUND_TIMEOUT = Duration.ofSeconds(5);
    private static final int MAX_PODS = 8192;
    private static final int PARALLEL_READS = 64;
    private final HttpClient http;

    GatewayInflightObservation() {
        this(HttpClient.newBuilder().connectTimeout(ROUND_TIMEOUT).build());
    }

    GatewayInflightObservation(HttpClient http) {
        this.http = http;
    }

    record Count(UUID incarnation, long value) {
    }

    record Pod(UUID incarnation, long startedBeforeCut, long finishedAfterCut, long lowerBound) {
    }

    record Sample(String runId, String observedAt, long routedHttpInflightLowerBound, List<Pod> pods) {
        long verifiedBound(String expectedRun, List<WorkerReport> workers) {
            Instant cut = Instant.parse(observedAt);
            if (!expectedRun.equals(runId) || workers.isEmpty() || pods == null || pods.isEmpty()
                    || pods.size() > MAX_PODS) {
                throw new IllegalArgumentException("Missing or mismatched gateway observation");
            }
            for (var worker : workers) {
                if (!runId.equals(worker.runId()) || !worker.coversSpike(cut)) {
                    throw new IllegalArgumentException("Observation outside the common worker spike window");
                }
            }
            var seen = new HashSet<UUID>();
            long total = 0;
            for (var pod : pods) {
                if (pod == null || pod.incarnation() == null || !seen.add(pod.incarnation())
                        || pod.startedBeforeCut() < 0 || pod.finishedAfterCut() < 0
                        || pod.startedBeforeCut() >= (1L << 53) || pod.finishedAfterCut() >= (1L << 53)
                        || pod.lowerBound() != Math.max(0, pod.startedBeforeCut() - pod.finishedAfterCut())) {
                    throw new IllegalArgumentException("Invalid gateway counters or duplicate incarnation");
                }
                total = Math.addExact(total, pod.lowerBound());
            }
            if (total != routedHttpInflightLowerBound) {
                throw new IllegalArgumentException("Inconsistent gateway observation total");
            }
            return total;
        }
    }

    Sample observe(String runId, List<URI> pods) throws Exception {
        if (runId == null || !runId.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,127}") || pods.isEmpty()
                || pods.size() > MAX_PODS) {
            throw new IllegalArgumentException("expected a run ID and 1 to " + MAX_PODS + " distinct gateway origins");
        }
        for (var uri : pods) {
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme())) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || !(uri.getPath().isEmpty() || uri.getPath().equals("/"))) {
                throw new IllegalArgumentException("supply direct pod origins without credentials, paths, or queries");
            }
        }
        var starts = round(pods, "started");
        // Every start sample precedes this cut; every finish sample follows it, even
        // with unsynchronized pod clocks.
        var cut = Instant.now();
        var ends = round(pods, "finished");
        var seen = new HashSet<UUID>();
        var rows = new ArrayList<Pod>();
        long total = 0;
        for (int i = 0; i < pods.size(); i++) {
            Count a = starts.get(i), b = ends.get(i);
            if (!a.incarnation().equals(b.incarnation()) || !seen.add(a.incarnation())) {
                throw new IOException("gateway restarted, changed targets, or was sampled more than once");
            }
            long floor = Math.max(0L, a.value() - b.value());
            total = Math.addExact(total, floor);
            rows.add(new Pod(a.incarnation(), a.value(), b.value(), floor));
        }
        return new Sample(runId, cut.toString(), total, List.copyOf(rows));
    }

    private List<Count> round(List<URI> pods, String phase) throws Exception {
        // Complete all start batches before the shared cut, never one cut per batch.
        var result = new ArrayList<Count>(pods.size());
        for (int from = 0; from < pods.size(); from += PARALLEL_READS) {
            result.addAll(batch(pods.subList(from, Math.min(pods.size(), from + PARALLEL_READS)), phase));
        }
        return result;
    }

    private List<Count> batch(List<URI> pods, String phase) throws Exception {
        String metric = "emall.gateway.routed." + phase;
        var requests = new ArrayList<CompletableFuture<HttpResponse<byte[]>>>();
        try {
            for (var pod : pods) {
                var request = HttpRequest.newBuilder(pod.resolve("/actuator/metrics/" + metric)).timeout(ROUND_TIMEOUT)
                        .header("Accept", "application/json").header("Cache-Control", "no-cache, no-store").build();
                requests.add(http.sendAsync(request, ignored -> new LimitedBody()));
            }
            CompletableFuture.allOf(requests.toArray(CompletableFuture[]::new)).get(ROUND_TIMEOUT.toMillis(),
                    TimeUnit.MILLISECONDS);
            var result = new ArrayList<Count>();
            for (var future : requests) {
                var response = future.join();
                if (response.statusCode() != 200) {
                    throw new IOException("gateway metric returned HTTP " + response.statusCode());
                }
                result.add(decode(metric, JSON.readTree(response.body())));
            }
            return result;
        } finally {
            requests.forEach(request -> request.cancel(true));
        }
    }

    static Count decode(String metric, JsonNode root) throws IOException {
        if (root == null || !metric.equals(root.path("name").asText()) || root.path("measurements").size() != 1) {
            throw new IOException("missing gateway counter");
        }
        var measure = root.path("measurements").path(0);
        double value = measure.path("value").asDouble(Double.NaN);
        if (!measure.path("statistic").asText().equals("COUNT") || !measure.path("value").isNumber()
                || !(value >= 0 && value < (1L << 53)) || value != Math.rint(value)) {
            throw new IOException("invalid gateway counter value");
        }
        UUID incarnation = null;
        for (var tag : root.path("availableTags")) {
            if (tag.path("tag").asText().equals("incarnation")) {
                if (incarnation != null || tag.path("values").size() != 1) {
                    throw new IOException("ambiguous gateway incarnation");
                }
                incarnation = UUID.fromString(tag.path("values").path(0).asText());
            }
        }
        if (incarnation == null) {
            throw new IOException("missing gateway incarnation");
        }
        return new Count(incarnation, (long) value);
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> delegate = HttpResponse.BodySubscribers.ofByteArray();
        private Flow.Subscription subscription;
        private long remaining = 32 * 1024;

        @Override
        public CompletionStage<byte[]> getBody() {
            return delegate.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription value) {
            subscription = value;
            delegate.onSubscribe(value);
        }

        @Override
        public void onNext(List<ByteBuffer> data) {
            for (var buffer : data) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    subscription.cancel();
                    delegate.onError(new IOException("gateway metric exceeded 32 KiB"));
                    return;
                }
            }
            delegate.onNext(data);
        }

        @Override
        public void onError(Throwable failure) {
            delegate.onError(failure);
        }

        @Override
        public void onComplete() {
            delegate.onComplete();
        }
    }
}
