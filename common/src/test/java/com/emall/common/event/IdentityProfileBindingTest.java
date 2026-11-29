package com.emall.common.event;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class IdentityProfileBindingTest {
    @Test
    void retainsTheHistoricalDigestButNeverAuthenticatesDifferentDirectoryKeyBytes() {
        String mobile = "13800000000";
        String expected = "b466af5756c17c647ef1afb321f161e7d94a000d3134f89d9f2bd55fb4fcc6d2";
        assertThat(IdentityProfileBinding.hash(mobile)).isEqualTo(expected);
        assertThat(IdentityProfileBinding.matches(mobile, expected)).isTrue();
        for (String other : new String[]{null, "", " " + mobile, mobile + " ", "deleted-1", "13800000001"}) {
            assertThat(IdentityProfileBinding.matches(other, expected)).isFalse();
        }
        assertThatThrownBy(() -> IdentityProfileBinding.hash(mobile + " "))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
