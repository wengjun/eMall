package com.emall.order.integration;

import com.alibaba.csp.sentinel.annotation.SentinelResource;
import com.alibaba.csp.sentinel.slots.block.BlockException;
import com.emall.common.rpc.InventoryMutationResult;
import com.emall.common.rpc.InventoryReservationView;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.rpc.ReserveInventoryCommand;
import com.emall.governance.recovery.AdaptiveRecoveryController;
import com.emall.common.web.OutboundDeadline;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import java.time.Instant;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;
import org.apache.dubbo.rpc.RpcContext;
import org.apache.dubbo.rpc.TimeoutCountDown;
import static org.apache.dubbo.common.constants.CommonConstants.TIME_COUNTDOWN_KEY;
import static org.apache.dubbo.common.constants.CommonConstants.TIMEOUT_KEY;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

@Service
public class InventoryClient {
    private final RestClient inventoryRestClient;
    private final AdaptiveRecoveryController recoveryController;
    private final String rpcProtocol;

    @DubboReference(check = false, retries = 0, timeout = 2000)
    private InventoryRpcService inventoryRpcService;

    @Autowired
    public InventoryClient(RestClient inventoryRestClient, AdaptiveRecoveryController recoveryController,
            @Value("${emall.rpc.protocol:http}") String rpcProtocol) {
        this.inventoryRestClient = inventoryRestClient;
        this.recoveryController = recoveryController;
        this.rpcProtocol = rpcProtocol;
        if ("dubbo".equalsIgnoreCase(rpcProtocol)) {
            // Keep Triple codec discovery off the first timed call.
            JsonUtils.getJson();
        }
    }

    public InventoryClient(RestClient inventoryRestClient, AdaptiveRecoveryController recoveryController) {
        this(inventoryRestClient, recoveryController, "http");
    }

    @SentinelResource(value = "order.inventory.reserve", blockHandler = "blockReserve", fallback = "fallbackReserve")
    public InventoryReservation reserve(ReserveInventoryRequest request) {
        requireTime(OutboundDeadline.remainingMillis(2000));
        return recoveryController.execute(false, () -> {
            InventoryReservation result;
            if (dubboEnabled()) {
                result = rpc(() -> inventoryRpcService.reserve(
                        new ReserveInventoryCommand(request.requestId(), request.skuId(), request.quantity())));
            } else {
                InventoryApiResponse response = inventoryRestClient.post().uri("/api/inventory/reservations")
                        .header("Idempotency-Key", request.requestId()).body(request).retrieve()
                        .body(InventoryApiResponse.class);
                result = successful(response);
            }
            return request.correlate(result);
        }, result -> !"UNAVAILABLE".equals(result.status()), () -> InventoryReservation.unavailable(request.requestId(),
                request.skuId(), request.quantity(), "DOWNSTREAM_RECOVERING"));
    }

    public InventoryReservation fallbackReserve(ReserveInventoryRequest request, Throwable error) {
        return InventoryReservation.unavailable(request.requestId(), request.skuId(), request.quantity(),
                "FALLBACK_ACCEPTED_FOR_ASYNC_RETRY");
    }

    public InventoryReservation blockReserve(ReserveInventoryRequest request, BlockException error) {
        return InventoryReservation.unavailable(request.requestId(), request.skuId(), request.quantity(),
                "SENTINEL_BLOCKED_FOR_ASYNC_RETRY");
    }

    public InventoryReservation getReservation(String requestId) {
        try {
            InventoryReservation result = dubboEnabled()
                    ? rpc(() -> inventoryRpcService.getReservation(requestId))
                    : successful(inventoryRestClient.get().uri("/api/inventory/reservations/{requestId}", requestId)
                            .retrieve().body(InventoryApiResponse.class));
            return result != null && requestId.equals(result.requestId()) ? result : null;
        } catch (HttpClientErrorException.NotFound ex) {
            return InventoryReservation.missing(requestId);
        }
    }

    @SentinelResource(value = "order.inventory.confirm", blockHandler = "blockConfirm", fallback = "fallbackConfirm")
    public InventoryReservation confirm(String requestId, long skuId, int quantity) {
        return mutate(requestId, skuId, quantity, false);
    }

    public InventoryReservation fallbackConfirm(String requestId, long skuId, int quantity, Throwable error) {
        return InventoryReservation.unavailable(requestId, skuId, quantity,
                "CONFIRM_FALLBACK_ACCEPTED_FOR_ASYNC_RETRY");
    }

    public InventoryReservation blockConfirm(String requestId, long skuId, int quantity, BlockException error) {
        return InventoryReservation.unavailable(requestId, skuId, quantity, "CONFIRM_SENTINEL_BLOCKED_FOR_ASYNC_RETRY");
    }

    @SentinelResource(value = "order.inventory.release", blockHandler = "blockRelease", fallback = "fallbackRelease")
    public InventoryReservation release(String requestId) {
        requireTime(OutboundDeadline.remainingMillis(2000));
        return recoveryController.execute(true, () -> {
            InventoryReservation result;
            if (dubboEnabled()) {
                result = rpc(() -> inventoryRpcService.release(requestId));
            } else {
                InventoryApiResponse response =
                        inventoryRestClient.post().uri("/api/inventory/reservations/{requestId}/release", requestId)
                                .retrieve().body(InventoryApiResponse.class);
                result = successful(response);
            }
            return correlate(requestId, result);
        }, result -> !"UNAVAILABLE".equals(result.status()),
                () -> InventoryReservation.unavailable(requestId, 0L, 0, "DOWNSTREAM_RECOVERING"));
    }

    public InventoryReservation fallbackRelease(String requestId, Throwable error) {
        return InventoryReservation.unavailable(requestId, 0L, 0, "RELEASE_FALLBACK_ACCEPTED_FOR_ASYNC_RETRY");
    }

    public InventoryReservation blockRelease(String requestId, BlockException error) {
        return InventoryReservation.unavailable(requestId, 0L, 0, "RELEASE_SENTINEL_BLOCKED_FOR_ASYNC_RETRY");
    }

    public InventoryReservation cancelReservation(String requestId, long skuId, int quantity) {
        InventoryReservation reply = mutate(requestId, skuId, quantity, true);
        return "UNAVAILABLE".equals(reply.status()) ? null : reply;
    }

    private InventoryReservation mutate(String requestId, long skuId, int quantity, boolean cancel) {
        requireTime(OutboundDeadline.remainingMillis(2000));
        var expected = new ReserveInventoryRequest(requestId, skuId, quantity);
        var response = recoveryController.execute(true,
                () -> dubboEnabled()
                        ? mutationResponse(invokeRpc(() -> cancel
                                ? inventoryRpcService.cancelMatching(requestId, skuId, quantity)
                                : inventoryRpcService.confirmMatching(requestId, skuId, quantity)))
                        : postMutation(expected, cancel ? "cancel" : "confirm"),
                reply -> {
                    if (businessRejection(reply)) {
                        return true;
                    }
                    var result = expected.correlate(successful(reply));
                    return cancel ? result.released() : !"UNAVAILABLE".equals(result.status());
                }, () -> null);
        if (response == null || !response.success()) {
            String reason = response == null ? "DOWNSTREAM_RECOVERING" : response.code();
            return InventoryReservation.unavailable(requestId, skuId, quantity, reason);
        }
        return expected.correlate(response.data());
    }

    private InventoryApiResponse mutationResponse(InventoryMutationResult result) {
        if (result == null) {
            return null;
        }
        return result.error() == null
                ? new InventoryApiResponse(true, "OK", null, toLocal(result.reservation()), null)
                : new InventoryApiResponse(false, result.error().name(), null, null, null);
    }

    private InventoryApiResponse postMutation(ReserveInventoryRequest expected, String action) {
        try {
            return inventoryRestClient
                    .post().uri("/api/inventory/reservations/{requestId}/{action}/{skuId}/{quantity}",
                            expected.requestId(), action, expected.skuId(), expected.quantity())
                    .retrieve().body(InventoryApiResponse.class);
        } catch (HttpClientErrorException.BadRequest | HttpClientErrorException.Conflict ex) {
            var response = ex.getResponseBodyAs(InventoryApiResponse.class);
            if (!businessRejection(response)) {
                throw ex;
            }
            return response;
        }
    }

    private boolean businessRejection(InventoryApiResponse reply) {
        return reply != null && !reply.success() && reply.data() == null
                && ("CONFLICT".equals(reply.code()) || "BAD_REQUEST".equals(reply.code()));
    }

    private static InventoryReservation successful(InventoryApiResponse response) {
        return response != null && response.success() ? response.data() : null;
    }

    private static InventoryReservation correlate(String requestId, InventoryReservation result) {
        if (result == null || !requestId.equals(result.requestId())) {
            return InventoryReservation.unavailable(requestId, 0L, 0, "INVALID_RESPONSE");
        }
        return result;
    }

    private InventoryReservation rpc(Supplier<InventoryReservationView> call) {
        return toLocal(invokeRpc(call));
    }

    private <T> T invokeRpc(Supplier<T> call) {
        var context = RpcContext.getClientAttachment();
        Object previous = context.getObjectAttachment(TIME_COUNTDOWN_KEY);
        Object oldTimeout = context.getObjectAttachment(TIMEOUT_KEY);
        long millis = OutboundDeadline.remainingMillis(2000);
        if (oldTimeout instanceof Number timeout) {
            millis = Math.min(millis, timeout.longValue());
        }
        if (RpcContext.getServerAttachment()
                .getObjectAttachment(TIME_COUNTDOWN_KEY) instanceof TimeoutCountDown upstream) {
            millis = Math.min(millis, upstream.timeRemaining(TimeUnit.MILLISECONDS));
        }
        if (previous instanceof TimeoutCountDown countdown) {
            millis = Math.min(millis, countdown.timeRemaining(TimeUnit.MILLISECONDS));
        }
        requireTime(millis);
        try {
            context.setObjectAttachment(TIME_COUNTDOWN_KEY,
                    TimeoutCountDown.newCountDown(millis, TimeUnit.MILLISECONDS));
            context.setObjectAttachment(TIMEOUT_KEY, (int) millis);
            return call.get();
        } finally {
            // Dubbo can clear the client attachment after an invocation.
            var current = RpcContext.getClientAttachment();
            current.setObjectAttachment(TIME_COUNTDOWN_KEY, previous);
            current.setObjectAttachment(TIMEOUT_KEY, oldTimeout);
        }
    }

    private boolean dubboEnabled() {
        return "dubbo".equalsIgnoreCase(rpcProtocol) && inventoryRpcService != null;
    }

    private void requireTime(long millis) {
        if (millis <= 0) {
            throw new BusinessException(ErrorCode.DOWNSTREAM_UNAVAILABLE, "inventory call deadline elapsed");
        }
    }

    private InventoryReservation toLocal(InventoryReservationView view) {
        return view == null
                ? null
                : new InventoryReservation(view.requestId(), view.skuId(), view.quantity(), view.status(),
                        view.reason(), view.expiresAt(), view.createdAt(), view.updatedAt());
    }

    public record ReserveInventoryRequest(String requestId, long skuId, int quantity) {
        public InventoryReservation correlate(InventoryReservation result) {
            return result != null && result.matches(requestId, skuId, quantity)
                    ? result
                    : InventoryReservation.unavailable(requestId, skuId, quantity, "INVALID_RESPONSE");
        }
    }

    public record InventoryReservation(String requestId, long skuId, int quantity, String status, String reason,
            Instant expiresAt, Instant createdAt, Instant updatedAt) {
        public boolean matches(String expectedId, long expectedSku, int expectedQuantity) {
            // A cancellation that beats the reserve creates a zero-quantity fence.
            boolean fence = quantity == 0 && "RELEASED".equals(status) && "CANCELLED_BEFORE_RESERVE".equals(reason);
            return expectedId.equals(requestId) && skuId == expectedSku && (quantity == expectedQuantity || fence);
        }

        public boolean reserved() {
            return "RESERVED".equals(status);
        }

        public boolean confirmed() {
            return "CONFIRMED".equals(status);
        }

        public boolean released() {
            return "RELEASED".equals(status) || "REJECTED".equals(status);
        }

        public boolean missing() {
            return "NOT_FOUND".equals(status);
        }

        static InventoryReservation unavailable(String requestId, long skuId, int quantity, String reason) {
            Instant now = Instant.now();
            return new InventoryReservation(requestId, skuId, quantity, "UNAVAILABLE", reason, now, now, now);
        }

        static InventoryReservation missing(String requestId) {
            Instant now = Instant.now();
            return new InventoryReservation(requestId, 0L, 0, "NOT_FOUND", null, now, now, now);
        }
    }

    public record InventoryApiResponse(boolean success, String code, String message, InventoryReservation data,
            Instant timestamp) {
    }
}
