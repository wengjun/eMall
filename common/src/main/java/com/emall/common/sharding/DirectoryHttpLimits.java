package com.emall.common.sharding;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("emall.sharding.route-directory.http")
public record DirectoryHttpLimits(@DefaultValue("250ms") Duration connectTimeout,
        @DefaultValue("800ms") Duration pointTimeout, @DefaultValue("3s") Duration maintenanceTimeout,
        @DefaultValue("32") int pointConcurrency, @DefaultValue("2") int maintenanceConcurrency,
        @DefaultValue("65536") int pointResponseBytes, @DefaultValue("8388608") int maintenanceResponseBytes) {
    public DirectoryHttpLimits {
        validateTimeout(connectTimeout);
        validateTimeout(pointTimeout);
        validateTimeout(maintenanceTimeout);
        if (connectTimeout.compareTo(pointTimeout) > 0 || connectTimeout.compareTo(maintenanceTimeout) > 0) {
            throw new IllegalArgumentException("directory connect timeout exceeds the request budget");
        }
        if (pointConcurrency < 1 || pointConcurrency > 1024 || maintenanceConcurrency < 1 || maintenanceConcurrency > 64
                || pointResponseBytes < 1 || maintenanceResponseBytes < 1
                || (long) pointResponseBytes * pointConcurrency
                        + (long) maintenanceResponseBytes * maintenanceConcurrency > 64L * 1024 * 1024) {
            throw new IllegalArgumentException("invalid directory concurrency or response-byte budget");
        }
    }

    private static void validateTimeout(Duration timeout) {
        if (timeout == null || timeout.compareTo(Duration.ofMillis(1)) < 0
                || timeout.compareTo(Duration.ofSeconds(30)) > 0) {
            throw new IllegalArgumentException("directory timeouts must be between 1 ms and 30 s");
        }
    }
}
