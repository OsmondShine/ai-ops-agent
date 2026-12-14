package com.example.aiops.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.aiops.context.ToolExecutionContext;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class ToolRegistryTest {

    @Test
    void registersAndResolvesToolByName() {
        AgentTool tool = new StubTool("sample_tool");
        ToolRegistry registry = new ToolRegistry(java.util.List.of(tool));

        assertThat(registry.getRequired("sample_tool")).isSameAs(tool);
        assertThat(registry.descriptors()).hasSize(1);
    }

    @Test
    void rejectsDuplicateToolNames() {
        assertThatThrownBy(() -> new ToolRegistry(java.util.List.of(
                new StubTool("same"), new StubTool("same"))))
                .isInstanceOf(IllegalStateException.class);
    }

    static class StubTool implements AgentTool {
        private final String name;
        StubTool(String name) { this.name = name; }
        @Override public ToolDescriptor descriptor() {
            return new ToolDescriptor(name, "test", ToolRiskLevel.READ_ONLY,
                    Set.of("TEST_READ"), Duration.ofSeconds(1));
        }
        @Override public Map<String, Object> execute(Map<String, Object> args,
                                                      ToolExecutionContext context) {
            return Map.of("status", "SUCCESS");
        }
    }
}
