package com.emall.inventory.rpc;

import com.emall.common.exception.BusinessException;
import com.emall.common.rpc.InventoryMutationResult;
import com.emall.common.rpc.InventoryReservationView;
import com.emall.common.rpc.InventoryRpcService;
import com.emall.common.rpc.ReserveInventoryCommand;
import com.emall.inventory.domain.InventoryReservation;
import com.emall.inventory.service.InventoryService;
import java.util.function.Supplier;
import org.apache.dubbo.common.utils.JsonUtils;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

@DubboService
@ConditionalOnProperty(name = "emall.rpc.protocol", havingValue = "dubbo")
public class InventoryDubboService implements InventoryRpcService {
    private final InventoryService inventoryService;

    public InventoryDubboService(InventoryService inventoryService) {
        this.inventoryService = inventoryService;
        // Load the Triple header codec before the first request.
        JsonUtils.getJson();
    }

    @Override
    public InventoryReservationView reserve(ReserveInventoryCommand command) {
        return toView(inventoryService.reserve(command.requestId(), command.skuId(), command.quantity()));
    }

    @Override
    public InventoryReservationView getReservation(String requestId) {
        return toView(inventoryService.reservation(requestId));
    }

    @Override
    public InventoryMutationResult confirmMatching(String requestId, long skuId, int quantity) {
        return mutate(() -> inventoryService.confirmMatching(requestId, skuId, quantity));
    }

    @Override
    public InventoryMutationResult cancelMatching(String requestId, long skuId, int quantity) {
        return mutate(() -> inventoryService.cancelMatching(requestId, skuId, quantity));
    }

    private InventoryMutationResult mutate(Supplier<InventoryReservation> action) {
        try {
            return new InventoryMutationResult(toView(action.get()), null);
        } catch (BusinessException rejected) {
            // Triple treats an unhandled provider exception as a transport failure.
            return new InventoryMutationResult(null, rejected.errorCode());
        }
    }

    @Override
    public InventoryReservationView confirm(String requestId) {
        return toView(inventoryService.confirm(requestId));
    }

    @Override
    public InventoryReservationView release(String requestId) {
        return toView(inventoryService.release(requestId));
    }

    @Override
    public InventoryReservationView cancelReservation(String requestId, long skuId) {
        return toView(inventoryService.cancelReservation(requestId, skuId));
    }

    private InventoryReservationView toView(InventoryReservation reservation) {
        return new InventoryReservationView(reservation.requestId(), reservation.skuId(), reservation.quantity(),
                reservation.status().name(), reservation.reason(), reservation.expiresAt(), reservation.createdAt(),
                reservation.updatedAt());
    }
}
