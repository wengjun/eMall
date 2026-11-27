package com.emall.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.time.Duration;
import java.net.URI;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.ClientHttpRequestExecution;
import org.springframework.http.client.ClientHttpResponse;

class OutboundHttpClientInterceptorTest {
    @Test
    void abandonedBodyReturnsExactlyOnePermitOnExpiry() throws Exception {
        var props = new OutboundHttpClientProperties();
        props.setTotalTimeout(Duration.ofMillis(150));
        var permits = new Semaphore(1);
        var client = new OutboundHttpClientInterceptor("abandoned", props, permits,
                new DownstreamRetryBudget(0, 0, System::nanoTime), null);
        var ok = response(HttpStatus.OK);
        when(ok.getBody()).thenReturn(new java.io.ByteArrayInputStream(new byte[]{1}));
        var response = client.intercept(request(HttpMethod.GET, "/", null), new byte[0], (r, b) -> ok);
        assertThat(permits.tryAcquire(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        response.close();
        assertThat(permits.availablePermits()).isZero();
    }
    @Test
    void holdsPermitUntilEofAndDoesNotReleaseTwiceOnClose() throws Exception {
        var properties = new OutboundHttpClientProperties();
        properties.setBulkheadMaxConcurrent(1);
        var client = new OutboundHttpClientInterceptor("slow-body", properties);
        var get = request(HttpMethod.GET, "/", null);
        ClientHttpRequestExecution send = (req, bytes) -> {
            var ok = response(HttpStatus.OK);
            when(ok.getBody()).thenReturn(new java.io.ByteArrayInputStream(new byte[]{1}));
            return ok;
        };
        var first = client.intercept(get, new byte[0], send);
        assertThatThrownBy(() -> client.intercept(get, new byte[0], send)).isInstanceOf(OutboundClientException.class);
        assertThat(first.getBody().readAllBytes()).containsExactly(1);
        try (var second = client.intercept(get, new byte[0], send)) {
            first.close();
            assertThatThrownBy(() -> client.intercept(get, new byte[0], send))
                    .isInstanceOf(OutboundClientException.class);
        }
    }
    @Test
    void shouldRetryRetriableServerResponse() throws Exception {
        OutboundHttpClientProperties properties = new OutboundHttpClientProperties();
        properties.setMaxAttempts(2);
        properties.setRetryBackoff(Duration.ZERO);
        OutboundHttpClientInterceptor interceptor = new OutboundHttpClientInterceptor("product-retry-test", properties);
        ClientHttpResponse first = response(HttpStatus.INTERNAL_SERVER_ERROR);
        ClientHttpResponse second = response(HttpStatus.OK);
        AtomicInteger calls = new AtomicInteger();
        ClientHttpRequestExecution execution = (request, body) -> calls.incrementAndGet() == 1 ? first : second;

        try (var result = interceptor.intercept(request(HttpMethod.GET, "/quote", null), new byte[0], execution)) {
            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(calls).hasValue(2);
    }

    @Test
    void retryRequiresBothTheRegisteredWriteContractAndAStableKey() throws Exception {
        var props = new OutboundHttpClientProperties();
        props.setRetryBackoff(Duration.ZERO);
        var interceptor = new OutboundHttpClientInterceptor("inventory", props, new Semaphore(2),
                new DownstreamRetryBudget(2, 0, System::nanoTime), "/reserve");
        for (var unsafe : java.util.List.of(request(HttpMethod.POST, "/charge", "key"),
                request(HttpMethod.POST, "/reserve", null), request(HttpMethod.PATCH, "/reserve", "key"))) {
            var calls = new AtomicInteger();
            try (var result = interceptor.intercept(unsafe, new byte[0], (r, b) -> {
                calls.incrementAndGet();
                return response(HttpStatus.SERVICE_UNAVAILABLE);
            })) {
                assertThat(result.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
            }
            assertThat(calls).hasValue(1);
        }
        var calls = new AtomicInteger();
        byte[] payload = {1, 2};
        try (var result = interceptor.intercept(request(HttpMethod.POST, "/reserve", "key"), payload, (r, b) -> {
            assertThat(r.getHeaders().getFirst("Idempotency-Key")).isEqualTo("key");
            assertThat(b).containsExactly(payload);
            if (calls.incrementAndGet() == 1) {
                throw new IOException("lost response");
            }
            return response(HttpStatus.OK);
        })) {
            assertThat(result.getStatusCode()).isEqualTo(HttpStatus.OK);
        }
        assertThat(calls).hasValue(2);
    }

    @Test
    void exhaustedBudgetStillAdmitsFirstAttemptsAndHonorsRetryAfter() throws Exception {
        var props = new OutboundHttpClientProperties();
        props.setRetryBurst(1);
        props.setRetriesPerSecond(0);
        props.setRetryBackoff(Duration.ZERO);
        var client = new OutboundHttpClientInterceptor("budget", props);
        var calls = new AtomicInteger();
        ClientHttpRequestExecution execution = (req, body) -> {
            var failure = response(HttpStatus.TOO_MANY_REQUESTS);
            if (calls.incrementAndGet() == 1) {
                failure.getHeaders().set("Retry-After", "5");
            }
            return failure;
        };
        for (int expected : new int[]{1, 3, 4}) {
            try (var rejected = client.intercept(request(HttpMethod.GET, "/", null), new byte[0], execution)) {
                assertThat(rejected.getStatusCode()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS);
                assertThat(calls).hasValue(expected);
            }
        }
    }

    @Test
    void retryTokensRefillAtConfiguredRateWithoutExceedingBurst() {
        var now = new AtomicLong();
        var budget = new DownstreamRetryBudget(1, 2, now::get);
        assertThat(budget.tryAcquire()).isTrue();
        now.set(499_000_000);
        assertThat(budget.tryAcquire()).isFalse();
        now.set(500_000_000);
        assertThat(budget.tryAcquire()).isTrue();
        now.set(5_000_000_000L);
        assertThat(budget.tryAcquire()).isTrue();
        assertThat(budget.tryAcquire()).isFalse();
    }

    private HttpRequest request(HttpMethod method, String path, String key) {
        var request = mock(HttpRequest.class);
        var headers = new HttpHeaders();
        if (key != null) {
            headers.set("Idempotency-Key", key);
        }
        when(request.getHeaders()).thenReturn(headers);
        when(request.getURI()).thenReturn(URI.create("http://example.test" + path));
        when(request.getMethod()).thenReturn(method);
        return request;
    }

    @Test
    void shouldRejectWhenBulkheadIsFull() throws Exception {
        OutboundHttpClientProperties properties = new OutboundHttpClientProperties();
        properties.setBulkheadMaxConcurrent(0);
        OutboundHttpClientInterceptor interceptor =
                new OutboundHttpClientInterceptor("inventory-bulkhead-test", properties);

        assertThatThrownBy(() -> interceptor.intercept(mock(HttpRequest.class), new byte[0],
                (request, body) -> response(HttpStatus.OK))).isInstanceOf(OutboundClientException.class)
                .satisfies(error -> assertThat(((OutboundClientException) error).category())
                        .isEqualTo(OutboundClientErrorCategory.BULKHEAD_REJECTED));
    }

    private ClientHttpResponse response(HttpStatus status) throws IOException {
        ClientHttpResponse response = mock(ClientHttpResponse.class);
        when(response.getStatusCode()).thenReturn(status);
        when(response.getHeaders()).thenReturn(new HttpHeaders());
        return response;
    }
}
