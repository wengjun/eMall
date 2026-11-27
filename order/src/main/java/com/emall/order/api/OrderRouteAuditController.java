package com.emall.order.api;

import com.emall.common.api.ApiResponse;
import com.emall.common.operations.InternalOperationAuthorizer;
import com.emall.common.sharding.ShardRouteDirectoryProperties;
import com.emall.common.sharding.ShardRouteIndex;
import com.emall.common.sharding.ShardRoutingOperations;
import com.emall.order.repository.OrderRepository;
import java.time.Instant;
import java.util.OptionalLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/operations/orders")
public class OrderRouteAuditController {
    private final OrderRepository orders;
    private final ShardRoutingOperations shards;
    private final ShardRouteIndex directory;
    private final ShardRouteDirectoryProperties properties;
    private final String token;

    public OrderRouteAuditController(OrderRepository orders, ShardRoutingOperations shards, ShardRouteIndex directory,
            ShardRouteDirectoryProperties properties, @Value("${emall.internal.operations-token}") String token) {
        this.orders = orders;
        this.shards = shards;
        this.directory = directory;
        this.properties = properties;
        this.token = token;
    }

    @GetMapping("/route-audit")
    public ApiResponse<Audit> audit(@RequestParam long orderId, @RequestParam long userId,
            @RequestParam String requestId, @RequestHeader("X-Internal-Token") String supplied) {
        InternalOperationAuthorizer.requireAuthorized(token, supplied);
        var local = shards.execute("order_record", userId, () -> orders.findById(orderId));
        OptionalLong idOwner = directory.authoritativeOwner("order-id", Long.toString(orderId));
        OptionalLong requestOwner = directory.authoritativeOwner("order-request", requestId);
        boolean matches = local.filter(o -> o.userId() == userId && requestId.equals(o.requestId())).isPresent();
        var retention = properties.retentionFor("order-request");
        boolean expired =
                matches && retention != null && !local.orElseThrow().createdAt().plus(retention).isAfter(Instant.now());
        return ApiResponse.ok(new Audit(local.isEmpty() ? "ABSENT" : matches ? "MATCH" : "MISMATCH",
                compare(idOwner, userId, false), compare(requestOwner, userId, expired)));
    }

    private String compare(OptionalLong owner, long expected, boolean expired) {
        return owner.isEmpty()
                ? (expired ? "EXPIRED" : "ABSENT")
                : owner.getAsLong() == expected ? "MATCH" : "MISMATCH";
    }

    public record Audit(String orderRow, String orderIdRoute, String requestRoute) {
    }
}
