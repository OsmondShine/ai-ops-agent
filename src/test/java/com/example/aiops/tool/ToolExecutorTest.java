package com.example.aiops.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.aiops.context.ToolExecutionContext;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ToolExecutorTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    @AfterEach
    void closePool() { pool.shutdownNow(); }

    @Test
    void executesReadOnlyToolWhenPermissionExists() {
        AgentTool tool = new AgentTool() {
            @Override public ToolDescriptor descriptor() {
                return new ToolDescriptor("read_tool", "test", ToolRiskLevel.READ_ONLY,
                        Set.of("OPS_READ"), Duration.ofSeconds(2));
            }
            @Override public Map<String, Object> execute(Map<String, Object> args,
                                                          ToolExecutionContext context) {
                return Map.of("answer", "ok");
            }
        };
        ToolExecutor executor = new ToolExecutor(new ToolRegistry(List.of(tool)), pool);
        ToolExecutionContext context = new ToolExecutionContext(
                "tenant", "user", "dev", Set.of("OPS_READ"), Set.of("default"), Set.of("gateway"), 30, "test-task");

        assertThat(executor.execute("read_tool", Map.of(), context))
                .containsEntry("answer", "ok");
    }

    @Test
    void rejectsToolWhenPermissionMissing() {
        AgentTool tool = new AgentTool() {
            @Override public ToolDescriptor descriptor() {
                return new ToolDescriptor("read_tool", "test", ToolRiskLevel.READ_ONLY,
                        Set.of("OPS_READ"), Duration.ofSeconds(2));
            }
            @Override public Map<String, Object> execute(Map<String, Object> args,
                                                          ToolExecutionContext context) {
                return Map.of("answer", "ok");
            }
        };
        ToolExecutor executor = new ToolExecutor(new ToolRegistry(List.of(tool)), pool);
        ToolExecutionContext context = new ToolExecutionContext(
                "tenant", "user", "dev", Set.of(), Set.of("default"), Set.of("gateway"), 30, "test-task");

        assertThatThrownBy(() -> executor.execute("read_tool", Map.of(), context))
                .isInstanceOf(SecurityException.class);
    }
}
