package com.emall.common.sharding;

import com.emall.common.web.OutboundDeadline;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.ClientHttpRequest;
import org.springframework.http.client.ClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpResponse;
import org.springframework.web.client.RestClient;

final class DirectoryHttpTransport {
    private static final byte[] EMPTY = new byte[0];
    private static final Set<String> MANAGED_HEADERS =
            Set.of("connection", "content-length", "expect", "host", "upgrade", "transfer-encoding");
    private final HttpClient client;
    private final MeterRegistry registry;
    private final Lane point;
    private final Lane maintenance;

    DirectoryHttpTransport(DirectoryHttpLimits limits, MeterRegistry registry) {
        this.registry = registry;
        client = HttpClient.newBuilder().connectTimeout(limits.connectTimeout())
                .followRedirects(HttpClient.Redirect.NEVER).build();
        point = new Lane("point", limits.pointConcurrency(), limits.pointTimeout(), limits.pointResponseBytes());
        maintenance = new Lane("maintenance", limits.maintenanceConcurrency(), limits.maintenanceTimeout(),
                limits.maintenanceResponseBytes());
    }

    RestClient.Builder point(RestClient.Builder base) {
        return base.clone().requestFactory(point);
    }

    RestClient.Builder maintenance(RestClient.Builder base) {
        return base.clone().requestFactory(maintenance);
    }

    private final class Lane implements ClientHttpRequestFactory {
        private final Semaphore slots;
        private final Duration budget;
        private final int maxBytes;
        private final String name;

        Lane(String name, int concurrency, Duration budget, int maxBytes) {
            slots = new Semaphore(concurrency);
            this.name = name;
            this.budget = budget;
            this.maxBytes = maxBytes;
            if (registry != null) {
                Gauge.builder("emall.directory.http.inflight", slots, s -> concurrency - s.availablePermits())
                        .tag("lane", name).register(registry);
            }
        }

        private void failure(String reason) {
            if (registry != null) {
                registry.counter("emall.directory.http.failures", "lane", name, "reason", reason).increment();
            }
        }

        @Override
        public ClientHttpRequest createRequest(URI uri, HttpMethod method) {
            long deadline = System.nanoTime()
                    + TimeUnit.MILLISECONDS.toNanos(OutboundDeadline.remainingMillis(budget.toMillis()));
            return new ClientHttpRequest() {
                private final HttpHeaders headers = new HttpHeaders();
                private final ByteArrayOutputStream payload = new ByteArrayOutputStream();

                public URI getURI() {
                    return uri;
                }

                public HttpMethod getMethod() {
                    return method;
                }

                public HttpHeaders getHeaders() {
                    return headers;
                }

                public OutputStream getBody() {
                    return payload;
                }

                public ClientHttpResponse execute() throws IOException {
                    return exchange(uri, method, headers, payload.toByteArray(), deadline);
                }
            };
        }

        private ClientHttpResponse exchange(URI uri, HttpMethod method, HttpHeaders headers, byte[] payload,
                long deadline) throws IOException {
            if (!slots.tryAcquire()) {
                failure("saturated");
                throw new IOException("directory concurrency limit reached");
            }
            boolean handedOff = false;
            try {
                var request = HttpRequest.newBuilder(uri).timeout(Duration.ofNanos(remaining(deadline)));
                headers.forEach((name, values) -> {
                    if (!MANAGED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                        values.forEach(value -> request.header(name, value));
                    }
                });
                var body = payload.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(payload);
                var collector = new LimitedBody(maxBytes);
                var pending = client.sendAsync(request.method(method.name(), body).build(), info -> {
                    if (info.statusCode() >= 300) {
                        collector.skip();
                    } else if (info.headers().firstValueAsLong("Content-Length").orElse(-1) > maxBytes) {
                        collector.tooLarge();
                    }
                    return collector;
                });
                HttpResponse<byte[]> result;
                try {
                    result = pending.get(remaining(deadline), TimeUnit.NANOSECONDS);
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    failure("interrupted");
                    throw new IOException("directory request interrupted", ex);
                } catch (TimeoutException ex) {
                    throw new SocketTimeoutException("directory response deadline elapsed");
                } catch (ExecutionException ex) {
                    if (ex.getCause() instanceof java.net.http.HttpTimeoutException) {
                        throw new SocketTimeoutException("directory response deadline elapsed");
                    }
                    failure(collector.oversized ? "oversized" : "transport");
                    throw new IOException("directory exchange failed", ex.getCause());
                } finally {
                    if (!pending.isDone()) {
                        collector.cancel();
                        pending.cancel(true);
                    }
                }
                var response = new Response(result, slots);
                handedOff = true;
                return response;
            } catch (SocketTimeoutException ex) {
                failure("timeout");
                throw ex;
            } finally {
                if (!handedOff) {
                    slots.release();
                }
            }
        }
    }

    private static long remaining(long deadline) throws SocketTimeoutException {
        long left = deadline - System.nanoTime();
        if (left <= 0) {
            throw new SocketTimeoutException("directory deadline elapsed");
        }
        return left;
    }

    private static final class LimitedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final int limit;
        private final CompletableFuture<byte[]> result = new CompletableFuture<>();
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private volatile Flow.Subscription subscription;
        private volatile boolean oversized;

        LimitedBody(int limit) {
            this.limit = limit;
        }

        void skip() {
            // A denial is authoritative at headers, even if its body never finishes.
            result.complete(EMPTY);
        }

        void tooLarge() {
            oversized = true;
            result.completeExceptionally(new IOException("directory response exceeds configured byte limit"));
        }

        void cancel() {
            result.cancel(false);
            var active = subscription;
            if (active != null) {
                active.cancel();
            }
        }

        public CompletableFuture<byte[]> getBody() {
            return result;
        }

        public void onSubscribe(Flow.Subscription next) {
            subscription = next;
            if (result.isDone()) {
                next.cancel();
            } else {
                next.request(Long.MAX_VALUE);
            }
        }

        public void onNext(List<ByteBuffer> buffers) {
            for (var buffer : buffers) {
                if (result.isDone()) {
                    return;
                }
                int count = buffer.remaining();
                if (count > limit - bytes.size()) {
                    tooLarge();
                    subscription.cancel();
                    return;
                }
                if (buffer.hasArray()) {
                    bytes.write(buffer.array(), buffer.arrayOffset() + buffer.position(), count);
                    buffer.position(buffer.limit());
                } else {
                    byte[] chunk = new byte[count];
                    buffer.get(chunk);
                    bytes.writeBytes(chunk);
                }
            }
        }

        public void onError(Throwable failure) {
            result.completeExceptionally(failure);
        }

        public void onComplete() {
            if (!result.isDone()) {
                result.complete(bytes.toByteArray());
            }
        }
    }

    private static final class Response implements ClientHttpResponse {
        private final HttpResponse<byte[]> response;
        private final HttpHeaders headers = new HttpHeaders();
        private final Semaphore slots;
        private final AtomicBoolean closed = new AtomicBoolean();

        Response(HttpResponse<byte[]> response, Semaphore slots) {
            this.response = response;
            this.slots = slots;
            response.headers().map().forEach(headers::put);
        }

        public HttpStatusCode getStatusCode() {
            return HttpStatusCode.valueOf(response.statusCode());
        }

        public String getStatusText() {
            return Integer.toString(response.statusCode());
        }

        public InputStream getBody() {
            return new ByteArrayInputStream(response.body());
        }

        public HttpHeaders getHeaders() {
            return headers;
        }

        public void close() {
            if (closed.compareAndSet(false, true)) {
                slots.release();
            }
        }
    }
}
