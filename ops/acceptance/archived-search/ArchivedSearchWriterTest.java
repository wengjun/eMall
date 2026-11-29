package com.emall.search.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import org.apache.http.HttpVersion;
import org.apache.http.entity.ByteArrayEntity;
import org.apache.http.message.BasicStatusLine;
import org.elasticsearch.client.Response;
import org.elasticsearch.client.ResponseException;
import org.junit.jupiter.api.Test;

class ArchivedSearchWriterTest {
    private static final String CONFLICT = "{\"error\":{\"type\":\"version_conflict_engine_exception\"}}";

    @Test
    void acceptsOnlyAnExplicitVersionConflictFromTheRestTransport() {
        assertThat(conflict(409, CONFLICT)).isTrue();
        assertThat(conflict(503, CONFLICT)).isFalse();
        assertThat(conflict(409, CONFLICT.replace("version_conflict_engine_exception", "unrelated"))).isFalse();
        assertThat(conflict(409, "")).isFalse();
        assertThat(conflict(409, "not JSON")).isFalse();
        assertThat(conflict(409, CONFLICT + " ".repeat(16_384))).isFalse();
    }

    private boolean conflict(int status, String body) {
        Response response = mock(Response.class);
        when(response.getStatusLine()).thenReturn(new BasicStatusLine(HttpVersion.HTTP_1_1, status, "test"));
        when(response.getEntity()).thenReturn(new ByteArrayEntity(body.getBytes(StandardCharsets.UTF_8)));
        ResponseException failure = mock(ResponseException.class);
        when(failure.getResponse()).thenReturn(response);
        return ElasticsearchVersionedDocumentWriter.isVersionConflict(failure);
    }
}
