package com.emall.common.sharding;

import com.emall.common.id.WorkerWindowAuthority;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

final class HttpWorkerWindowAuthority implements WorkerWindowAuthority {
    private final RestClient client;

    HttpWorkerWindowAuthority(RestClient.Builder builder, String endpoint, String token) {
        if (token == null || token.isBlank()) {
            throw new IllegalStateException("Snowflake worker leasing requires an internal operations token");
        }
        this.client = builder.clone().baseUrl(endpoint).defaultHeader("X-Internal-Token", token).build();
    }

    @Override
    public boolean reserve(Window window) {
        try {
            var response = client.post().uri("/internal/shard-routes/worker-windows").body(window).retrieve()
                    .body(Receipt.class);
            if (response == null || !response.success() || !window.equals(response.data())) {
                throw new IllegalStateException("Routing did not acknowledge the requested worker window");
            }
            return true;
        } catch (HttpClientErrorException.Conflict denied) {
            return false;
        }
    }

    private record Receipt(boolean success, Window data) {
    }
}
