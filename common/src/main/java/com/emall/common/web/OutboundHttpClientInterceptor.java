package com.emall.common.web;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpRequest;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.http.client.ClientHttpResponse;

public class OutboundHttpClientInterceptor implements ClientHttpRequestInterceptor {
    private final String clientName;
    private final OutboundHttpClientProperties properties;
    private final Semaphore bulkhead;
    private final DownstreamRetryBudget budget;
    private final String replayablePostPath;

    public OutboundHttpClientInterceptor(String clientName, OutboundHttpClientProperties properties) {
        this(clientName, properties, new Semaphore(properties.getBulkheadMaxConcurrent()), new DownstreamRetryBudget(
                properties.getRetryBurst(), properties.getRetriesPerSecond(), System::nanoTime), null);
    }

    OutboundHttpClientInterceptor(String clientName, OutboundHttpClientProperties properties, Semaphore bulkhead,
            DownstreamRetryBudget budget, String replayablePostPath) {
        this.clientName = clientName;
        this.properties = properties;
        this.bulkhead = bulkhead;
        this.budget = budget;
        this.replayablePostPath = replayablePostPath;
    }

    @Override
    public ClientHttpResponse intercept(HttpRequest request, byte[] body, ClientHttpRequestExecution execution)
            throws IOException {
        if (!bulkhead.tryAcquire()) {
            throw exception(OutboundClientErrorCategory.BULKHEAD_REJECTED, "bulkhead rejected", null);
        }
        boolean handedOff = false;
        try (var ignored = OutboundDeadline.start(properties.getTotalTimeout())) {
            int attempts = replayable(request) ? Math.max(1, properties.getMaxAttempts()) : 1;
            for (int attempt = 1;; attempt++) {
                if (OutboundDeadline.remainingNanos() < 1_000_000) {
                    throw exception(OutboundClientErrorCategory.TIMEOUT, "outbound deadline elapsed", null);
                }
                DeadlineResponse response;
                try {
                    response =
                            new DeadlineResponse(execution.execute(request, body), OutboundDeadline.remainingNanos());
                } catch (IOException ex) {
                    boolean timeout = ex instanceof SocketTimeoutException || ex instanceof HttpTimeoutException;
                    if ((!timeout && ex instanceof InterruptedIOException) || !retry(attempt, attempts)) {
                        throw exception(timeout
                                ? OutboundClientErrorCategory.TIMEOUT
                                : OutboundClientErrorCategory.TRANSPORT_ERROR, "downstream request failed", ex);
                    }
                    continue;
                }
                try {
                    int status = response.getStatusCode().value();
                    if ((status == 429 || status == 500 || status == 502 || status == 503 || status == 504)
                            && !response.getHeaders().containsKey(HttpHeaders.RETRY_AFTER)
                            && retry(attempt, attempts)) {
                        response.close();
                        continue;
                    }
                    response.onCompletion(bulkhead::release);
                    handedOff = true;
                    return response;
                } catch (RuntimeException | IOException ex) {
                    response.close();
                    throw ex;
                }
            }
        } finally {
            if (!handedOff) {
                bulkhead.release();
            }
        }
    }

    private boolean replayable(HttpRequest request) {
        if (request.getMethod() == HttpMethod.GET || request.getMethod() == HttpMethod.HEAD) {
            return true;
        }
        return request.getMethod() == HttpMethod.POST && replayablePostPath != null
                && replayablePostPath.equals(request.getURI().getRawPath())
                && org.springframework.util.StringUtils.hasText(request.getHeaders().getFirst("Idempotency-Key"));
    }

    private boolean retry(int attempt, int attempts) {
        if (attempt >= attempts || Thread.currentThread().isInterrupted()) {
            return false;
        }
        long base = Math.max(0, Math.min(500L, properties.getRetryBackoff().toMillis()));
        long delayLimit = Math.min(500L, base * (1L << Math.min(attempt - 1, 10)));
        long delay = TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(delayLimit + 1));
        if (OutboundDeadline.remainingNanos() - delay < 1_000_000 || !budget.tryAcquire()) {
            return false;
        }
        try {
            TimeUnit.NANOSECONDS.sleep(delay);
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw exception(OutboundClientErrorCategory.TRANSPORT_ERROR, "retry interrupted", ex);
        }
    }

    private OutboundClientException exception(OutboundClientErrorCategory category, String message, Throwable cause) {
        return new OutboundClientException(clientName, category, message, cause);
    }
}
