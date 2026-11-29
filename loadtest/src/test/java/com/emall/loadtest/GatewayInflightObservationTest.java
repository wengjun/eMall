package com.emall.loadtest;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class GatewayInflightObservationTest {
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
