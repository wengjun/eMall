package com.emall.common.id;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.UUID;

@FunctionalInterface
public interface WorkerWindowAuthority {
    boolean reserve(Window window);

    // Only timestamps in [startMillis, endMillis) may be encoded into IDs.
    record Window(@JsonProperty(required = true) long workerId, UUID holder, long startMillis, long endMillis) {
        public static final long MAX_TTL_MILLIS = 300_000;

        public Window {
            if (workerId < 0 || workerId >= 1024 || holder == null || startMillis <= 0 || endMillis <= startMillis
                    || endMillis - startMillis > MAX_TTL_MILLIS) {
                throw new IllegalArgumentException("Invalid Snowflake worker window");
            }
        }

        boolean contains(long timestamp) {
            return timestamp >= startMillis && timestamp < endMillis;
        }
    }
}
