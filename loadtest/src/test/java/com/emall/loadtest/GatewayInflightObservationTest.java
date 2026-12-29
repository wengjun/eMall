package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GatewayInflightObservationTest {
    @Test
    @SuppressWarnings("unchecked")
    void samplesAllGatewayReplicasBeforeReadingAnyCompletionCounter() throws Exception {
        var client = mock(HttpClient.class);
        var starts = new AtomicInteger();
        var pods = IntStream.range(0, 300).mapToObj(i -> URI.create("http://gateway-" + i + ":8080")).toList();
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(call -> {
            HttpRequest request = call.getArgument(0);
            var metric = request.uri().getPath().substring("/actuator/metrics/".length());
            boolean first = metric.endsWith(".started");
            if (first) {
                starts.incrementAndGet();
            } else {
                assertThat(starts).hasValue(pods.size());
            }
            var id = UUID.nameUUIDFromBytes(request.uri().getHost().getBytes(StandardCharsets.UTF_8));
            var body = """
                    {"name":"%s","measurements":[{"statistic":"COUNT","value":%d}],
                     "availableTags":[{"tag":"incarnation","values":["%s"]}]}
                    """.formatted(metric, first ? 12 : 9, id);
            HttpResponse<byte[]> reply = mock(HttpResponse.class);
            when(reply.statusCode()).thenReturn(200);
            when(reply.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
            return CompletableFuture.completedFuture(reply);
        });
        var observation = new GatewayInflightObservation(client).observe("multi-batch", pods);
        assertThat(observation.pods()).hasSize(300);
        assertThat(observation.routedHttpInflightLowerBound()).isEqualTo(900);
    }

    @ParameterizedTest
    @ValueSource(strings = {"-1", "2.5", "9007199254740992", "\"123\"", "null"})
    void rejectsInexactAndInvalidCounters(String value) throws Exception {
        var metric = new ObjectMapper().readTree("""
                {"name":"started","measurements":[{"statistic":"COUNT","value":%s}],
                 "availableTags":[{"tag":"incarnation","values":["00000000-0000-0000-0000-000000000001"]}]}
                """.formatted(value));
        assertThatThrownBy(() -> GatewayInflightObservation.decode("started", metric)).isInstanceOf(IOException.class)
                .hasMessageContaining("counter value");
    }

    @ParameterizedTest
    @ValueSource(strings = {"file:///tmp/example", "http://name:secret@localhost", "http://localhost/proxy",
            "http://localhost?token=secret"})
    void acceptsOnlyDirectOrigins(String target) {
        assertThatThrownBy(() -> new GatewayInflightObservation().observe("sample", List.of(URI.create(target))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
