package com.example.aiops.agent.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunPersistenceService;
import com.example.aiops.persistence.AgentRunLifecycleService;
import com.example.aiops.persistence.AgentRunPersistenceService.StepRef;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.OpsAiTools;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolExecutor;
import com.example.aiops.tool.ToolRegistry;
import com.example.aiops.tool.ToolRiskLevel;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

class AgentExecutionEngineTest {
    private final LlmClient llmClient = mock(LlmClient.class);
    private final ToolExecutor toolExecutor = mock(ToolExecutor.class);
    private final ToolRegistry toolRegistry = mock(ToolRegistry.class);
    private final AgentRunPersistenceService persistence = mock(AgentRunPersistenceService.class);
    private final AgentRunLifecycleService lifecycle = mock(AgentRunLifecycleService.class);
    private final JsonMapper mapper = JsonMapper.builder().build();
    private final ExecutorService llmPool = Executors.newFixedThreadPool(2);
    private AgentExecutionEngine engine;
    private ToolExecutionContext context;

    @BeforeEach
    void setUp() {
        AgentProperties properties = new AgentProperties();
        engine = new AgentExecutionEngine(llmClient, toolExecutor, toolRegistry,
                new OpsAiTools(toolExecutor), persistence, lifecycle, properties,
                new ToolResultSanitizer(mapper), mapper, llmPool);
        context = new ToolExecutionContext("tenant-a", "user-a", "test",
                Set.of("OPS_METRICS_READ"), Set.of("default"), Set.of("gateway"), 30, "run-1");
        when(persistence.startStep(anyString(), anyString(), anyString(), any()))
                .thenAnswer(inv -> new StepRef("llm-" + System.nanoTime(), "run-1", 1));
        when(persistence.startStep(anyString(), anyString(), anyString(), any(), anyString()))
                .thenAnswer(inv -> new StepRef("tool-" + System.nanoTime(), "run-1", 2));
    }

    @AfterEach
    void close() { llmPool.shutdownNow(); }

    private AgentTool metricsTool() {
        return new AgentTool() {
            @Override public ToolDescriptor descriptor() {
                return new ToolDescriptor("query_service_metrics", "metrics",
                        ToolRiskLevel.READ_ONLY, Set.of("OPS_METRICS_READ"), Duration.ofSeconds(2));
            }
            @Override public Map<String,Object> execute(Map<String,Object> args, ToolExecutionContext ctx) {
                return Map.of("p95", 120);
            }
        };
    }

    @Test
    void runtimeOwnsToolCallLoopAndCorrelatesToolResult() {
        String args = """
                {"serviceName":"gateway","lookbackMinutes":15}
                """.trim();
        ToolCall call = new ToolCall("call-1", "function", "query_service_metrics", args);
        when(llmClient.complete(any()))
                .thenReturn(new LlmResponse("", List.of(call), "test-model", "tool_calls", 20, 5))
                .thenReturn(new LlmResponse("P95 is elevated.", List.of(), "test-model", "stop", 12, 4));
        when(toolRegistry.getRequired("query_service_metrics")).thenReturn(metricsTool());
        when(toolExecutor.execute(eq("query_service_metrics"), anyMap(), same(context), eq("call-1")))
                .thenReturn(Map.of("p95", 120));

        String answer = engine.execute("run-1", context, "system", "diagnose gateway", Instant.now());

        assertThat(answer).isEqualTo("P95 is elevated.");
        ArgumentCaptor<LlmRequest> requests = ArgumentCaptor.forClass(LlmRequest.class);
        verify(llmClient, times(2)).complete(requests.capture());
        assertThat(requests.getAllValues().get(1).messages()).extracting(AgentMessage::role)
                .containsExactly("SYSTEM", "USER", "ASSISTANT", "TOOL");
        assertThat(requests.getAllValues().get(1).messages().getLast().content()).contains("p95");
        verify(toolExecutor).execute(eq("query_service_metrics"),
                eq(Map.of("serviceName", "gateway", "lookbackMinutes", 15)), same(context), eq("call-1"));
        verify(persistence).appendToolMessage(eq("run-1"), eq("call-1"),
                eq("query_service_metrics"), anyString());
        verify(persistence).completeRun("run-1", "P95 is elevated.");
    }

    @Test
    void invalidToolJsonIsRejectedBeforeToolExecution() {
        ToolCall invalid = new ToolCall("call-bad", "function", "query_service_metrics", "{invalid");
        when(llmClient.complete(any()))
                .thenReturn(new LlmResponse("", List.of(invalid), "test-model", "tool_calls", 10, 2))
                .thenReturn(new LlmResponse("I could not query metrics.", List.of(),
                        "test-model", "stop", 10, 4));

        String answer = engine.execute("run-1", context, "system", "diagnose", Instant.now());

        assertThat(answer).isEqualTo("I could not query metrics.");
        verifyNoInteractions(toolRegistry);
        verify(toolExecutor, never()).execute(anyString(), anyMap(), any(), anyString());
        verify(persistence).failStep(any(StepRef.class),
                eq("ToolCallRejected"), eq("Tool call rejected by runtime"));
    }

    @Test
    void iterationBudgetStopsEndlessToolCalling() {
        String args = """
                {"serviceName":"gateway","lookbackMinutes":15}
                """.trim();
        ToolCall call = new ToolCall("call-1", "function", "query_service_metrics", args);
        when(llmClient.complete(any()))
                .thenReturn(new LlmResponse("", List.of(call), "test-model", "tool_calls", 10, 2));
        when(toolRegistry.getRequired("query_service_metrics")).thenReturn(metricsTool());
        when(toolExecutor.execute(eq("query_service_metrics"), anyMap(), same(context), eq("call-1")))
                .thenReturn(Map.of("p95", 120));
        AgentProperties limited = new AgentProperties();
        limited.setMaxLlmIterations(1);
        engine = new AgentExecutionEngine(llmClient, toolExecutor, toolRegistry,
                new OpsAiTools(toolExecutor), persistence, lifecycle, limited,
                new ToolResultSanitizer(mapper), mapper, llmPool);

        assertThatThrownBy(() -> engine.execute("run-1", context, "system", "diagnose", Instant.now()))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("iteration budget");
        verify(llmClient, times(1)).complete(any());
    }
}
