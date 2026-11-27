package com.emall.common.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClientException;

class OutboundDeadlineHttpIT {
    @Test
    void expiredParentStopsBeforeSendingAndDoesNotLeakToTheNextCall() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var hits = new AtomicInteger();
        server.createContext("/", exchange -> {
            try (exchange) {
                hits.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        var props = new OutboundHttpClientProperties();
        props.setMaxAttempts(1);
        props.setReadTimeout(Duration.ofSeconds(5));
        server.start();
        try (var factory = new OutboundHttpClientFactory(props)) {
            var client = factory.restClient("deadline", "http://127.0.0.1:" + server.getAddress().getPort());
            try (var ignored = OutboundDeadline.start(Duration.ofNanos(1))) {
                assertThatThrownBy(() -> client.get().retrieve().toBodilessEntity())
                        .isInstanceOf(OutboundClientException.class);
            }
            assertThat(hits).hasValue(0);
            client.get().retrieve().toBodilessEntity();
            assertThat(hits).hasValue(1);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void stalledResponseBodyCannotOutliveTheRetryDeadline() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var release = new CountDownLatch(1);
        var sentHeaders = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 100);
                exchange.getResponseBody().write('a');
                exchange.getResponseBody().flush();
                sentHeaders.countDown();
                release.await(8, TimeUnit.SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        var props = new OutboundHttpClientProperties();
        props.setTotalTimeout(Duration.ofSeconds(2));
        server.start();
        try (var factory = new OutboundHttpClientFactory(props)) {
            var client = factory.restClient("stalled", "http://127.0.0.1:" + server.getAddress().getPort());
            long start = System.nanoTime();
            assertThatThrownBy(() -> client.get().retrieve().body(String.class))
                    .isInstanceOf(RestClientException.class);
            assertThat(sentHeaders.getCount()).isZero();
            assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
