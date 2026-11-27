package com.emall.order.integration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.common.rpc.PriceQuoteView;
import com.emall.common.web.OutboundHttpClientFactory;
import com.emall.common.web.OutboundHttpClientProperties;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.governance.recovery.AdaptiveRecoveryPolicy;
import com.emall.order.domain.OrderStatus;
import com.emall.order.repository.InMemoryOrderRepository;
import com.emall.order.repository.InMemoryOutboxRepository;
import com.emall.order.service.OrderService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import org.junit.jupiter.api.Test;

class ReservationReplayHttpIT {
    @Test
    void responseLossPreservesTheReservationKeyAndDoesNotReexecuteCheckout() throws Exception {
        String path = "/api/inventory/reservations";
        String key = "lost-reservation";
        var writes = Collections.synchronizedList(new ArrayList<String>());
        var mapper = new ObjectMapper();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(path, exchange -> {
            try (exchange) {
                var json = mapper.readTree(exchange.getRequestBody());
                writes.add(exchange.getRequestHeaders().getFirst("Idempotency-Key") + ":"
                        + json.required("requestId").textValue() + ":" + json.required("quantity").intValue());
                if (writes.size() == 1) {
                    return;
                }
                byte[] reply = """
                        {"success":true,"data":{"requestId":"lost-reservation","skuId":3,
                         "quantity":2,"status":"RESERVED"}}
                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(202, reply.length);
                exchange.getResponseBody().write(reply);
            }
        });
        var props = new OutboundHttpClientProperties();
        props.setTotalTimeout(Duration.ofSeconds(5));
        props.setReadTimeout(Duration.ofSeconds(3));
        props.setRetryBurst(1);
        props.setRetriesPerSecond(0);
        props.setRetryBackoff(Duration.ZERO);
        server.start();
        try (var factory = new OutboundHttpClientFactory(props)) {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            var rest = factory.restClientWithIdempotentPost("inventory", base, path);
            var inventory =
                    new InventoryClient(rest, new AdaptiveRecoveryController(AdaptiveRecoveryPolicy.standard()));
            var quotes = mock(ProductQuoteClient.class);
            when(quotes.quote(3, 2)).thenReturn(
                    new PriceQuoteView(3, BigDecimal.ONE, 2, BigDecimal.valueOf(2), "CNY", 1, Instant.now()));
            var outbox = new InMemoryOutboxRepository();
            var orders = new OrderService(new InMemoryOrderRepository(), outbox, new SnowflakeIdGenerator(1), inventory,
                    quotes);
            var first = orders.create(key, 7, 3, 2);
            assertThat(first.status()).isEqualTo(OrderStatus.CREATED);
            assertThat(orders.create(key, 7, 3, 2)).isEqualTo(first);
            assertThat(first.inventoryReservationId()).isEqualTo(key);
            assertThat(outbox.findPublishable(Instant.now(), 10)).hasSize(1);
            assertThat(writes).containsExactly(key + ":" + key + ":2", key + ":" + key + ":2");
        } finally {
            server.stop(0);
        }
    }
}
