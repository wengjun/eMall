package com.emall.inventory.domain;

import com.fasterxml.jackson.annotation.JsonGetter;
import java.time.Instant;

public record InventoryReservation(String requestId, long skuId, int quantity, Integer bucketNo,
        ReservationStatus status, String reason, Instant expiresAt, Instant createdAt, Instant updatedAt) {
    public static final int MAX_BUCKETS = 256;
    // Legacy writers must not mistake a split hold for a base-row reservation.
    public static final int SPLIT_BUCKET = -1;

    public boolean split() {
        return bucketNo != null && bucketNo == SPLIT_BUCKET;
    }

    @JsonGetter("bucketNo")
    public Integer singleBucketNo() {
        return split() ? null : bucketNo;
    }

    public InventoryReservation confirm() {
        return new InventoryReservation(requestId, skuId, quantity, bucketNo, ReservationStatus.CONFIRMED, reason,
                expiresAt, createdAt, Instant.now());
    }

    public InventoryReservation release() {
        return new InventoryReservation(requestId, skuId, quantity, bucketNo, ReservationStatus.RELEASED, reason,
                expiresAt, createdAt, Instant.now());
    }

    public static InventoryReservation reserved(String requestId, long skuId, int quantity, Integer bucketNo,
            Instant expiresAt) {
        Instant now = Instant.now();
        return new InventoryReservation(requestId, skuId, quantity, bucketNo, ReservationStatus.RESERVED, "RESERVED",
                expiresAt, now, now);
    }

    public static InventoryReservation rejected(String requestId, long skuId, int quantity, String reason) {
        Instant now = Instant.now();
        return new InventoryReservation(requestId, skuId, quantity, null, ReservationStatus.REJECTED, reason, now, now,
                now);
    }

    public static InventoryReservation cancelledBeforeReserve(String requestId, long skuId) {
        Instant now = Instant.now();
        return new InventoryReservation(requestId, skuId, 0, null, ReservationStatus.RELEASED,
                "CANCELLED_BEFORE_RESERVE", now, now, now);
    }

    public boolean cancellationFence() {
        return status == ReservationStatus.RELEASED && quantity == 0 && "CANCELLED_BEFORE_RESERVE".equals(reason);
    }
}
