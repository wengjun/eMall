package com.emall.inventory.rpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import com.emall.common.api.ErrorCode;
import com.emall.common.exception.BusinessException;
import com.emall.inventory.service.InventoryService;
import org.apache.dubbo.common.utils.JsonUtils;
import org.junit.jupiter.api.Test;

class InventoryDubboServiceTest {
    @Test
    void initializesTheHeaderCodecBeforeReceivingTraffic() {
        try (var codec = mockStatic(JsonUtils.class)) {
            new InventoryDubboService(mock(InventoryService.class));
            codec.verify(JsonUtils::getJson);
        }
    }

    @Test
    void distinguishesRejectedMutationsFromInfrastructureFailures() {
        var inventory = mock(InventoryService.class);
        var service = new InventoryDubboService(inventory);
        when(inventory.confirmMatching("held", 7, 2))
                .thenThrow(new BusinessException(ErrorCode.CONFLICT, "quantity mismatch"));
        when(inventory.cancelMatching("held", 7, 2)).thenThrow(new IllegalStateException("database offline"));

        var result = service.confirmMatching("held", 7, 2);
        assertThat(result.error()).isEqualTo(ErrorCode.CONFLICT);
        assertThat(result.reservation()).isNull();
        assertThatThrownBy(() -> service.cancelMatching("held", 7, 2)).isInstanceOf(IllegalStateException.class)
                .hasMessage("database offline");
    }
}
