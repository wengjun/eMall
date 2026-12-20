package com.emall.inventory.api;

import com.emall.common.api.ApiResponse;
import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.inventory.domain.InventoryBucket;
import com.emall.inventory.domain.InventoryItem;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.service.InventoryService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/inventory")
public class InventoryController {
    private final InventoryService inventoryService;

    public InventoryController(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
    }

    @GetMapping("/{skuId}")
    public ApiResponse<InventoryItem> getStock(@PathVariable long skuId) {
        return ApiResponse.ok(inventoryService.get(skuId));
    }

    @PostMapping("/{skuId}/stock")
    public ApiResponse<InventoryItem> addStock(@PathVariable long skuId, @Valid @RequestBody AddStockRequest request) {
        return ApiResponse.ok(inventoryService.addStock(request.requestId(), skuId, request.quantity()));
    }

    @GetMapping("/{skuId}/buckets")
    public ApiResponse<List<InventoryBucket>> buckets(@PathVariable long skuId) {
        return ApiResponse.ok(inventoryService.buckets(skuId));
    }

    @PostMapping("/{skuId}/buckets")
    public ApiResponse<List<InventoryBucket>> initializeBuckets(@PathVariable long skuId,
            @Valid @RequestBody InitBucketsRequest request) {
        return ApiResponse.ok(inventoryService.initializeBuckets(skuId, request.bucketCount()));
    }

    @PostMapping("/reservations")
    @ResponseStatus(HttpStatus.ACCEPTED)
    public ApiResponse<InventoryReservation> reserve(@Valid @RequestBody ReserveInventoryRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        if (key != null && !key.equals(request.requestId())) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "idempotency key must match the reservation request ID");
        }
        return ApiResponse.ok(inventoryService.reserve(request.requestId(), request.skuId(), request.quantity()));
    }

    @GetMapping("/reservations/{requestId}")
    public ApiResponse<InventoryReservation> reservation(@PathVariable String requestId) {
        return ApiResponse.ok(inventoryService.reservation(requestId));
    }

    @PostMapping("/reservations/{requestId}/confirm/{skuId}/{quantity}")
    public ApiResponse<InventoryReservation> confirmMatching(@PathVariable String requestId,
            @PathVariable @Positive long skuId, @PathVariable @Positive int quantity) {
        return ApiResponse.ok(inventoryService.confirmMatching(requestId, skuId, quantity));
    }

    @PostMapping("/reservations/{requestId}/cancel/{skuId}/{quantity}")
    public ApiResponse<InventoryReservation> cancelMatching(@PathVariable String requestId,
            @PathVariable @Positive long skuId, @PathVariable @Positive int quantity) {
        return ApiResponse.ok(inventoryService.cancelMatching(requestId, skuId, quantity));
    }

    @PostMapping("/reservations/{requestId}/confirm")
    public ApiResponse<InventoryReservation> confirm(@PathVariable String requestId) {
        return ApiResponse.ok(inventoryService.confirm(requestId));
    }

    @PostMapping("/reservations/{requestId}/release")
    public ApiResponse<InventoryReservation> release(@PathVariable String requestId) {
        return ApiResponse.ok(inventoryService.release(requestId));
    }

    @PostMapping("/reservations/{requestId}/cancel/{skuId}")
    public ApiResponse<InventoryReservation> cancelReservation(@PathVariable String requestId,
            @PathVariable @Positive long skuId) {
        return ApiResponse.ok(inventoryService.cancelReservation(requestId, skuId));
    }

    public record AddStockRequest(@NotBlank String requestId, @Positive int quantity) {
    }

    public record InitBucketsRequest(@Positive @Max(256) int bucketCount) {
    }

    public record ReserveInventoryRequest(@NotBlank String requestId, @Positive long skuId, @Positive int quantity) {
    }
}
