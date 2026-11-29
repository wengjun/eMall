package com.emall.testsupport;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

class MySqlContractSelectionTest {
    private final BooleanSupplier unexpectedProbe = () -> {
        throw new AssertionError("A requested backend must not fall back to another backend");
    };

    @Test
    void strictDockerWinsEvenWhenNativeIsConfigured() {
        assertThat(MySqlContractDatabase.select(true, "native", unexpectedProbe))
                .isEqualTo(MySqlContractDatabase.Backend.DOCKER);
    }

    @Test
    void explicitNativeInstallationDoesNotProbeDocker() {
        assertThat(MySqlContractDatabase.select(false, "native", unexpectedProbe))
                .isEqualTo(MySqlContractDatabase.Backend.NATIVE);
    }

    @Test
    void autoDetectionOnlySkipsWhenNoBackendWasRequestedAndDockerIsUnavailable() {
        assertThat(MySqlContractDatabase.select(false, "", () -> true)).isEqualTo(MySqlContractDatabase.Backend.DOCKER);
        assertThat(MySqlContractDatabase.select(false, " ", () -> false))
                .isEqualTo(MySqlContractDatabase.Backend.UNAVAILABLE);
    }
}
