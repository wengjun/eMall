package com.emall.common.web;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import javax.net.ssl.SSLContext;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

public class OutboundHttpClientFactory implements AutoCloseable {
    private final OutboundHttpClientProperties properties;
    private final ExecutorService executor;
    private final HttpClient httpClient;
    private final ConcurrentMap<String, Semaphore> bulkheads = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, DownstreamRetryBudget> budgets = new ConcurrentHashMap<>();

    public OutboundHttpClientFactory(OutboundHttpClientProperties properties) {
        this.properties = properties;
        this.executor = Executors.newFixedThreadPool(properties.getMaxConnections());
        this.httpClient =
                HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).executor(executor).build();
    }

    public RestClient restClient(String clientName, String baseUrl) {
        return restClient(clientName, baseUrl, httpClient, null);
    }

    public RestClient restClientWithIdempotentPost(String clientName, String baseUrl, String path) {
        return restClient(clientName, baseUrl, httpClient, path);
    }

    public RestClient restClient(String clientName, String baseUrl, SSLContext sslContext) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(properties.getConnectTimeout()).executor(executor)
                .sslContext(sslContext).build();
        return restClient(clientName, baseUrl, client, null);
    }

    private RestClient restClient(String clientName, String baseUrl, HttpClient client, String replayablePostPath) {
        var bulkhead = bulkheads.computeIfAbsent(clientName, k -> new Semaphore(properties.getBulkheadMaxConcurrent()));
        var budget = budgets.computeIfAbsent(clientName, k -> new DownstreamRetryBudget(properties.getRetryBurst(),
                properties.getRetriesPerSecond(), System::nanoTime));
        return RestClient.builder().baseUrl(baseUrl).requestFactory((uri, method) -> {
            var transport = new JdkClientHttpRequestFactory(client);
            long remaining = OutboundDeadline.remainingNanos();
            if (remaining < 1_000_000) {
                throw new java.net.SocketTimeoutException("outbound deadline elapsed");
            }
            transport.setReadTimeout(Duration.ofNanos(Math.min(remaining, properties.getReadTimeout().toNanos())));
            return transport.createRequest(uri, method);
        }).requestInterceptor(new TraceIdClientHttpRequestInterceptor())
                .requestInterceptor(
                        new OutboundHttpClientInterceptor(clientName, properties, bulkhead, budget, replayablePostPath))
                .build();
    }

    public Duration timeoutBudget() {
        return properties.getTotalTimeout();
    }

    @Override
    public void close() {
        executor.shutdown();
    }
}
