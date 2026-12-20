package com.emall.common.rpc;

import com.emall.common.api.ErrorCode;
import java.io.Serializable;

public record InventoryMutationResult(InventoryReservationView reservation, ErrorCode error) implements Serializable {
    public InventoryMutationResult {
        if ((reservation == null) == (error == null)) {
            throw new IllegalArgumentException("a mutation must return either a reservation or an error");
        }
    }
}
