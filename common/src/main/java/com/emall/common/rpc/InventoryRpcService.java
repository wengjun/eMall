package com.emall.common.rpc;

public interface InventoryRpcService {
    InventoryReservationView reserve(ReserveInventoryCommand command);

    InventoryReservationView getReservation(String requestId);

    InventoryMutationResult confirmMatching(String requestId, long skuId, int quantity);

    InventoryMutationResult cancelMatching(String requestId, long skuId, int quantity);

    InventoryReservationView confirm(String requestId);

    InventoryReservationView release(String requestId);

    InventoryReservationView cancelReservation(String requestId, long skuId);
}
