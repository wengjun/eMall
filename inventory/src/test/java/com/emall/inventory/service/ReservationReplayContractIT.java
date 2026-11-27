package com.emall.inventory.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.emall.common.id.SnowflakeIdGenerator;
import com.emall.inventory.api.InventoryController;
import com.emall.inventory.api.InventoryExceptionHandler;
import com.emall.inventory.repository.InMemoryInventoryRepository;
import com.emall.inventory.repository.InMemoryOutboxRepository;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ReservationReplayContractIT {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void reservationIdIsStableAcrossHttpReplays(boolean bucketed) throws Exception {
        var stock = new InventoryService(new InMemoryInventoryRepository(), new InMemoryOutboxRepository(),
                new SnowflakeIdGenerator(1));
        stock.addStock("initial", 3, 20);
        if (bucketed) {
            stock.initializeBuckets(3, 2);
        }
        var mvc = MockMvcBuilders.standaloneSetup(new InventoryController(stock))
                .setControllerAdvice(new InventoryExceptionHandler()).build();
        String body = """
                {"requestId":"checkout","skuId":3,"quantity":2}
                """;
        String path = "/api/inventory/reservations";
        mvc.perform(post(path).header("Idempotency-Key", "other").contentType("application/json").content(body))
                .andExpect(status().isBadRequest());
        assertThat(stock.get(3).reserved()).isZero();
        mvc.perform(post(path).contentType("application/json").content(body)).andExpect(status().isAccepted());
        mvc.perform(post(path).header("Idempotency-Key", "checkout").contentType("application/json").content(body))
                .andExpect(status().isAccepted()).andExpect(jsonPath("$.data.status").value("RESERVED"));
        assertThat(stock.get(3).reserved()).isEqualTo(2);
        assertThat(stock.get(3).available()).isEqualTo(18);
        mvc.perform(post(path + "/late/cancel/3")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));
        mvc.perform(post(path).header("Idempotency-Key", "late").contentType("application/json")
                .content(body.replace("checkout", "late"))).andExpect(status().isAccepted())
                .andExpect(jsonPath("$.data.status").value("RELEASED"));
        assertThat(stock.get(3).reserved()).isEqualTo(2);
    }
}
