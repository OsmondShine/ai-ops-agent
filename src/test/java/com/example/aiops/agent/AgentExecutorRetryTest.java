package com.example.aiops.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.example.aiops.agent.runtime.AgentExecutionEngine;
import com.example.aiops.agent.runtime.AgentRetryBackoffScheduler;
import com.example.aiops.agent.runtime.LlmInvocationException;
import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunLifecycleService;
import com.example.aiops.persistence.AgentRunPersistenceService;
import java.net.SocketTimeoutException;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AgentExecutorRetryTest {

    @Test
    void retriesOnlyTransientFailuresUsingNewRunAttemptsAndDurableBackoff() throws Exception {
        AgentExecutionEngine engine = mock(AgentExecutionEngine.class);
        OpsCallerContextProvider callerProvider = mock(OpsCallerContextProvider.class);
        AgentRunPersistenceService persistence = mock(AgentRunPersistenceService.class);
        AgentRunLifecycleService lifecycle = mock(AgentRunLifecycleService.class);
        AgentRetryBackoffScheduler scheduler = mock(AgentRetryBackoffScheduler.class);
        ToolExecutionContext caller = new ToolExecutionContext("tenant-a", "user-a", "test",
                Set.of("OPS_METRICS_READ"), Set.of("default"), Set.of("gateway"), 30, "task");
        when(callerProvider.current()).thenReturn(caller);
        when(engine.execute(anyString(), any(), anyString(), anyString(), any()))
                .thenThrow(new LlmInvocationException("LLM request failed", new SocketTimeoutException()))
                .thenReturn("Recovered answer");
        AgentProperties properties = new AgentProperties();
        properties.setRetryInitialDelayMillis(1);
        properties.setRetryMaxDelayMillis(1);
        AgentExecutor executor = new AgentExecutor(engine, callerProvider, properties, persistence, lifecycle, scheduler);

        AgentResponse response = executor.execute(new AgentRequest("gateway", "Check latency", 30));

        assertThat(response.answer()).isEqualTo("Recovered answer");
        verify(persistence, times(1)).failRun(anyString(), eq("LlmInvocationException"), anyString());
        verify(lifecycle).scheduleRetryWait(anyString(), eq(1L));
        verify(scheduler).await(1L);
        verify(lifecycle, never()).completeRetryWait(anyString());
        verify(lifecycle).createRetryRun(anyString(), anyString(), any(), anyString(), any(),
                any(), isNull(), anyString());
        verify(engine, times(2)).execute(anyString(), any(), anyString(), anyString(), any());
    }



    @Test
    void successfulAutomaticRetryMovesIdempotencyKeyToFinalAttempt() {
        AgentExecutionEngine engine = mock(AgentExecutionEngine.class);
        OpsCallerContextProvider callerProvider = mock(OpsCallerContextProvider.class);
        AgentRunPersistenceService persistence = mock(AgentRunPersistenceService.class);
        AgentRunLifecycleService lifecycle = mock(AgentRunLifecycleService.class);
        AgentRetryBackoffScheduler scheduler = mock(AgentRetryBackoffScheduler.class);
        ToolExecutionContext caller = new ToolExecutionContext("tenant-a", "user-a", "test",
                Set.of("OPS_METRICS_READ"), Set.of("default"), Set.of("gateway"), 30, "task");
        when(callerProvider.current()).thenReturn(caller);
        when(persistence.createRunIdempotent(anyString(), any(), anyString(), any(),
                eq("diagnose-key"), anyString(), any()))
                .thenAnswer(inv -> new AgentRunPersistenceService.RunSubmission(inv.getArgument(0), true));
        when(engine.execute(anyString(), any(), anyString(), anyString(), any()))
                .thenThrow(new LlmInvocationException("provider timeout", new SocketTimeoutException()))
                .thenReturn("Recovered answer");
        AgentProperties properties = new AgentProperties();
        properties.setRetryInitialDelayMillis(1);
        properties.setRetryMaxDelayMillis(1);
        AgentExecutor executor = new AgentExecutor(engine, callerProvider, properties, persistence, lifecycle, scheduler);

        AgentResponse response = executor.execute(
                new AgentRequest("gateway", "Check latency", 30), null, "diagnose-key");

        verify(persistence).updateIdempotentRun(
                "tenant-a", "user-a", "diagnose-key", response.taskId());
        verify(persistence).createRunIdempotent(anyString(), any(), anyString(), any(),
                eq("diagnose-key"), anyString(), any());
        verify(lifecycle).createRetryRun(anyString(), anyString(), any(), anyString(), any(),
                any(), isNull(), anyString());
    }

    @Test
    void doesNotRetryDatabaseFailuresEvenWhenTheirCauseLooksLikeATimeout() {
        AgentExecutionEngine engine = mock(AgentExecutionEngine.class);
        OpsCallerContextProvider callerProvider = mock(OpsCallerContextProvider.class);
        AgentRunPersistenceService persistence = mock(AgentRunPersistenceService.class);
        AgentRunLifecycleService lifecycle = mock(AgentRunLifecycleService.class);
        AgentRetryBackoffScheduler scheduler = mock(AgentRetryBackoffScheduler.class);
        ToolExecutionContext caller = new ToolExecutionContext("tenant-a", "user-a", "test",
                Set.of("OPS_METRICS_READ"), Set.of("default"), Set.of("gateway"), 30, "task");
        when(callerProvider.current()).thenReturn(caller);
        doThrow(new IllegalStateException("database unavailable", new SocketTimeoutException()))
                .when(persistence).createRunWithDeadline(anyString(), any(), anyString(), any(), any());
        AgentExecutor executor = new AgentExecutor(engine, callerProvider, new AgentProperties(),
                persistence, lifecycle, scheduler);

        assertThatThrownBy(() -> executor.execute(new AgentRequest("gateway", "Check latency", 30)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("database unavailable");
        verifyNoInteractions(engine);
        verify(lifecycle, never()).scheduleRetryWait(anyString(), anyLong());
    }

    @Test
    void doesNotRetryNonTransientFailures() {
        AgentExecutionEngine engine = mock(AgentExecutionEngine.class);
        OpsCallerContextProvider callerProvider = mock(OpsCallerContextProvider.class);
        AgentRunPersistenceService persistence = mock(AgentRunPersistenceService.class);
        AgentRunLifecycleService lifecycle = mock(AgentRunLifecycleService.class);
        AgentRetryBackoffScheduler scheduler = mock(AgentRetryBackoffScheduler.class);
        ToolExecutionContext caller = new ToolExecutionContext("tenant-a", "user-a", "test",
                Set.of("OPS_METRICS_READ"), Set.of("default"), Set.of("gateway"), 30, "task");
        when(callerProvider.current()).thenReturn(caller);
        when(engine.execute(anyString(), any(), anyString(), anyString(), any()))
                .thenThrow(new SecurityException("denied"));
        AgentExecutor executor = new AgentExecutor(engine, callerProvider, new AgentProperties(),
                persistence, lifecycle, scheduler);

        assertThatThrownBy(() -> executor.execute(new AgentRequest("gateway", "Check latency", 30)))
                .isInstanceOf(SecurityException.class);
        verify(lifecycle, never()).scheduleRetryWait(anyString(), anyLong());
        verify(engine, times(1)).execute(anyString(), any(), anyString(), anyString(), any());
    }
}
