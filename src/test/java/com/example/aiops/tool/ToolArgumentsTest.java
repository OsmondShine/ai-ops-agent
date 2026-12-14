package com.example.aiops.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ToolArgumentsTest {

    @Test
    void acceptsSafeServiceName() {
        assertThat(ToolArguments.requiredName(Map.of("serviceName", "video-list"), "serviceName"))
                .isEqualTo("video-list");
    }

    @Test
    void rejectsPromqlInjectionInServiceName() {
        assertThatThrownBy(() -> ToolArguments.requiredName(
                Map.of("serviceName", "gateway\",job=~\".*"), "serviceName"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void enforcesLookbackUpperBound() {
        assertThatThrownBy(() -> ToolArguments.boundedLookback(
                Map.of("lookbackMinutes", 121), 120))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
