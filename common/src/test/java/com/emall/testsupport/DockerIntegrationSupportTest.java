package com.emall.testsupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class DockerIntegrationSupportTest {
    @Test
    void cachedAbsenceIsNeverASkipWhenDockerIsRequired() {
        var checks = new AtomicInteger();
        var probe = new DockerIntegrationSupport.Probe(() -> {
            checks.incrementAndGet();
            return false;
        });
        assertThat(probe.available(false)).isFalse();
        for (int i = 0; i < 2; i++) {
            assertThatThrownBy(() -> probe.available(true)).hasMessageContaining("Docker is required");
        }
        assertThat(checks).hasValue(1);
    }

    @Test
    void availableRuntimeEnablesBothModes() {
        var probe = new DockerIntegrationSupport.Probe(() -> true);
        assertThat(probe.available(true)).isTrue();
        assertThat(probe.available(false)).isTrue();
    }
}
