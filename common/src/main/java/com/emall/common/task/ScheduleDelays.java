package com.emall.common.task;

import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;

public final class ScheduleDelays {
    private final Environment environment;

    ScheduleDelays(Environment environment) {
        this.environment = environment;
    }

    public long millis(String key, long defaultMillis) {
        String value = environment.getProperty(key, Long.toString(defaultMillis));
        try {
            long delay = DurationStyle.detectAndParse(value).toMillis();
            if (delay > 0) {
                return delay;
            }
        } catch (IllegalArgumentException | ArithmeticException ex) {
            throw new IllegalArgumentException("Invalid schedule delay for " + key, ex);
        }
        throw new IllegalArgumentException(key + " must be at least one millisecond");
    }
}
