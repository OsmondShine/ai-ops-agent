package com.example.aiops.persistence;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.distributed.AgentRunSubmitService;
import com.example.aiops.distributed.AgentRunLeaseService;
import com.example.aiops.distributed.AgentRunLeaseRecovery;
import com.example.aiops.distributed.AgentDistributedRetryService;
import com.example.aiops.distributed.AgentRunRetryScheduler;
import com.example.aiops.distributed.AgentOutboxFailureService;
import com.example.aiops.distributed.AgentRabbitDeadLetterListener;
import com.example.aiops.distributed.WorkerLeaseContext;
import java.time.Duration;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import com.example.aiops.persistence.AgentRunLifecycleService;
import com.example.aiops.persistence.RunCancelledException;
import com.example.aiops.persistence.RunTimedOutException;
import java.util.Map;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.flyway.autoconfigure.FlywayAutoConfiguration;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.json.JsonMapper;
import org.springframework.web.server.ResponseStatusException;
import org.testcontainers.mysql.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@Testcontainers(disabledWithoutDocker = true)
@ImportAutoConfiguration(FlywayAutoConfiguration.class)
@Import({
        AgentRunPersistenceService.class,
        AgentRunQueryService.class,
        AgentRunLifecycleService.class,
        AgentRunSubmitService.class,
        AgentRunLeaseService.class,
        AgentDistributedRetryService.class,
        AgentOutboxFailureService.class,
        AgentPersistenceIntegrationTest.JacksonTestConfiguration.class
})
class AgentPersistenceIntegrationTest {

    @Container
    static final MySQLContainer MYSQL = new MySQLContainer("mysql:8.4")
            .withDatabaseName("ai_ops_agent_test")
            .withUsername("ai_ops_agent")
            .withPassword("test-password");

    @DynamicPropertySource
    static void databaseProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", MYSQL::getUsername);
        registry.add("spring.datasource.password", MYSQL::getPassword);
        registry.add("spring.datasource.driver-class-name", MYSQL::getDriverClassName);
        registry.add("spring.flyway.enabled", () -> true);
        registry.add("spring.flyway.locations", () -> "classpath:db/migration");
    }

    @Autowired
    private AgentRunPersistenceService persistenceService;

    @Autowired
    private AgentRunQueryService queryService;

    @Autowired
    private AgentRunLifecycleService lifecycleService;

    @Autowired
    private AgentRunSubmitService submitService;

    @Autowired
    private AgentRunLeaseService leaseService;

    @Autowired
    private AgentDistributedRetryService retryService;

    @Autowired
    private AgentOutboxFailureService outboxFailureService;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private JsonMapper testJsonMapper;

    @Test
    void persistsSuccessfulRunStepsMessagesAndEvents() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");

        persistenceService.createRun(runId, caller, "Diagnose gateway latency",
                Map.of("serviceName", "gateway", "lookbackMinutes", 30));
        persistenceService.setRunDeadline(runId, Instant.now().plusSeconds(300));

        AgentRunPersistenceService.StepRef llmStep =
                persistenceService.startStep(runId, "LLM", "chat_completion",
                        Map.of("promptChars", 512));
        AgentRunPersistenceService.StepRef toolStep =
                persistenceService.startStep(runId, "TOOL", "query_service_metrics",
                        Map.of("serviceName", "gateway"));

        persistenceService.completeStep(toolStep,
                Map.of("resultKeys", 4, "resultType", "object"));
        persistenceService.completeStep(llmStep,
                Map.of("answerChars", 128, "empty", false));
        persistenceService.completeRun(runId, "P95 latency is elevated.");

        AgentRunDetailResponse detail =
                queryService.getRunDetail(runId, caller.tenantId(), caller.userId());

        assertThat(detail.runId()).isEqualTo(runId);
        assertThat(detail.status()).isEqualTo("SUCCEEDED");
        assertThat(detail.finalAnswer()).isEqualTo("P95 latency is elevated.");
        assertThat(detail.totalToolCalls()).isEqualTo(1);
        assertThat(detail.currentStep()).isEqualTo(2);
        assertThat(detail.version()).isGreaterThanOrEqualTo(4);
        assertThat(detail.deadlineAt()).isNotNull();
        assertThat(detail.request().get("serviceName").asText()).isEqualTo("gateway");

        assertThat(detail.steps()).hasSize(2);
        assertThat(detail.steps()).extracting(AgentRunStepResponse::stepNo)
                .containsExactly(1, 2);
        assertThat(detail.steps()).extracting(AgentRunStepResponse::status)
                .containsExactly("SUCCEEDED", "SUCCEEDED");
        assertThat(detail.steps().get(1).input().get("serviceName").asText())
                .isEqualTo("gateway");

        assertThat(detail.messages()).hasSize(2);
        assertThat(detail.messages()).extracting(AgentRunMessageResponse::role)
                .containsExactly("USER", "ASSISTANT");
        assertThat(detail.messages().get(1).content())
                .isEqualTo("P95 latency is elevated.");

        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_CREATED", "RUN_STARTED", "STEP_STARTED",
                        "STEP_SUCCEEDED", "RUN_SUCCEEDED");
        assertThat(detail.stepsTruncated()).isFalse();
        assertThat(detail.messagesTruncated()).isFalse();
        assertThat(detail.eventsTruncated()).isFalse();
    }

    @Test
    void persistsFailedStepAndRunWithoutExposingInternalExceptionMessage() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, caller, "Diagnose JVM memory",
                Map.of("serviceName", "gateway"));

        AgentRunPersistenceService.StepRef toolStep =
                persistenceService.startStep(runId, "TOOL", "search_service_logs",
                        Map.of("logType", "jvm"));
        persistenceService.failStep(toolStep, "SocketTimeoutException",
                "Tool execution failed");
        persistenceService.failRun(runId, "ToolExecutionException",
                "Agent execution failed");

        AgentRunDetailResponse detail =
                queryService.getRunDetail(runId, caller.tenantId(), caller.userId());

        assertThat(detail.status()).isEqualTo("FAILED");
        assertThat(detail.errorCode()).isEqualTo("ToolExecutionException");
        assertThat(detail.errorMessage()).isEqualTo("Agent execution failed");
        assertThat(detail.steps()).singleElement().satisfies(step -> {
            assertThat(step.status()).isEqualTo("FAILED");
            assertThat(step.errorCode()).isEqualTo("SocketTimeoutException");
            assertThat(step.errorMessage()).isEqualTo("Tool execution failed");
        });
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("STEP_FAILED", "RUN_FAILED");
    }

    @Test
    void hidesRunsOwnedByAnotherUserOrTenantAsNotFound() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext owner = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, owner, "Sensitive task", Map.of());

        assertThatThrownBy(() -> queryService.getRunDetail(runId, "tenant-a", "user-b"))
                .isInstanceOf(AgentRunNotFoundException.class);
        assertThatThrownBy(() -> queryService.getRunDetail(runId, "tenant-b", "user-a"))
                .isInstanceOf(AgentRunNotFoundException.class);
    }

    @Test
    void rejectsMissingCallerIdentity() {
        assertThatThrownBy(() -> queryService.getRunDetail("task-id", " ", "user-a"))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    void persistsAssistantToolCallsToolResultsAndTokenUsage() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, caller, "Diagnose gateway latency", Map.of());
        AgentRunPersistenceService.StepRef step = persistenceService.startStep(
                runId, "TOOL", "query_service_metrics", Map.of("argumentCount", 2), "call-123");
        persistenceService.completeStep(step, Map.of("resultKeys", 3));
        String arguments = """
                {"serviceName":"gateway"}
                """.trim();
        String toolResult = """
                {"ok":true,"p95":120}
                """.trim();
        persistenceService.appendAssistantMessage(runId, "", List.of(Map.of(
                "id", "call-123", "type", "function", "name", "query_service_metrics",
                "arguments", arguments)),
                "spring-ai-openai-compatible", "test-model", "tool_calls", 12, 4, 16, false);
        persistenceService.appendToolMessage(runId, "call-123", "query_service_metrics", toolResult);
        persistenceService.completeRun(runId, "Gateway P95 is elevated.");
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());

        assertThat(detail.totalTokens()).isEqualTo(16);
        assertThat(detail.steps()).singleElement().satisfies(saved -> {
            assertThat(saved.toolCallId()).isEqualTo("call-123");
            assertThat(saved.status()).isEqualTo("SUCCEEDED");
        });
        assertThat(detail.messages()).hasSize(4);
        assertThat(detail.messages().get(1).role()).isEqualTo("ASSISTANT");
        assertThat(detail.messages().get(1).toolCalls().get(0).get("id").asText()).isEqualTo("call-123");
        assertThat(detail.messages().get(1).model()).isEqualTo("test-model");
        assertThat(detail.messages().get(2).role()).isEqualTo("TOOL");
        assertThat(detail.messages().get(2).toolCallId()).isEqualTo("call-123");
        assertThat(detail.messages().get(2).toolName()).isEqualTo("query_service_metrics");
    }


    @Test
    void cancellationMovesThroughRequestedToCancelledAndPersistsEvents() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, caller, "Cancel this run", Map.of());

        assertThat(lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId())).isTrue();
        assertThatThrownBy(() -> lifecycleService.checkpoint(runId, Instant.now().plusSeconds(60)))
                .isInstanceOf(RunCancelledException.class);

        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("CANCELLED");
        assertThat(detail.cancelRequested()).isTrue();
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_CANCEL_REQUESTED", "RUN_CANCELLED");
        assertThat(lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId())).isFalse();
    }

    @Test
    void runDeadlineTransitionsToTimedOutAndCommitsEvent() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, caller, "Timeout this run", Map.of());

        assertThatThrownBy(() -> lifecycleService.checkpoint(runId, Instant.now().minusSeconds(1)))
                .isInstanceOf(RunTimedOutException.class);

        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("TIMED_OUT");
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_TIMED_OUT");
    }

    @Test
    void startupRecoveryFailsAbandonedRunAndRunningStepsWithoutReplay() {
        String runId = UUID.randomUUID().toString();
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        persistenceService.createRun(runId, caller, "Recover this run", Map.of());
        AgentRunPersistenceService.StepRef step = persistenceService.startStep(
                runId, "TOOL", "query_service_metrics", Map.of("argumentCount", 1));

        assertThat(lifecycleService.recoverAbandonedRuns()).isEqualTo(1);

        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("FAILED");
        assertThat(detail.errorCode()).isEqualTo("PROCESS_RESTARTED");
        assertThat(detail.steps()).singleElement().satisfies(saved -> {
            assertThat(saved.stepId()).isEqualTo(step.stepId());
            assertThat(saved.status()).isEqualTo("FAILED");
            assertThat(saved.errorCode()).isEqualTo("PROCESS_RESTARTED");
        });
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_RECOVERY_FAILED");
    }


    @Test
    void manualRetryCreatesNewAttemptAndPreservesOriginalRun() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String originalId = UUID.randomUUID().toString();
        String retryId = UUID.randomUUID().toString();
        persistenceService.createRun(originalId, caller, "Retry gateway diagnosis",
                Map.of("serviceName", "gateway", "question", "Check latency", "lookbackMinutes", 30));
        persistenceService.failRun(originalId, "SocketTimeoutException", "Agent execution failed");

        assertThat(lifecycleService.createRetryRun(retryId, originalId, caller,
                "Retry gateway diagnosis",
                Map.of("serviceName", "gateway", "question", "Check latency", "lookbackMinutes", 30),
                Instant.now().plusSeconds(300), null, null)).isEqualTo(2);

        AgentRunDetailResponse original = queryService.getRunDetail(
                originalId, caller.tenantId(), caller.userId());
        AgentRunDetailResponse retry = queryService.getRunDetail(
                retryId, caller.tenantId(), caller.userId());
        assertThat(original.status()).isEqualTo("FAILED");
        assertThat(retry.status()).isEqualTo("RUNNING");
        assertThat(retry.retryOfRunId()).isEqualTo(originalId);
        assertThat(retry.attemptNo()).isEqualTo(2);
        assertThat(retry.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_RETRY_CREATED");
    }


    @Test
    void retryLimitIsEnforcedAcrossTheEntireAttemptChain() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String first = UUID.randomUUID().toString();
        String second = UUID.randomUUID().toString();
        String third = UUID.randomUUID().toString();
        String fourth = UUID.randomUUID().toString();
        persistenceService.createRun(first, caller, "Retry chain", Map.of());
        persistenceService.failRun(first, "TransientFailure", "failed");

        assertThat(lifecycleService.createRetryRun(second, first, caller, "Retry chain", Map.of(),
                Instant.now().plusSeconds(60), null, null)).isEqualTo(2);
        persistenceService.failRun(second, "TransientFailure", "failed");

        assertThat(lifecycleService.createRetryRun(third, second, caller, "Retry chain", Map.of(),
                Instant.now().plusSeconds(60), null, null)).isEqualTo(3);
        persistenceService.failRun(third, "TransientFailure", "failed");

        assertThatThrownBy(() -> lifecycleService.createRetryRun(
                fourth, third, caller, "Retry chain", Map.of(), Instant.now().plusSeconds(60), null, null))
                .isInstanceOf(AgentRunConflictException.class)
                .hasMessageContaining("Maximum retry attempts");
    }


    @Test
    void idempotentSubmissionReusesRunAndRejectsPayloadMismatch() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String key = "diagnose-request-001";
        String firstId = UUID.randomUUID().toString();
        String duplicateId = UUID.randomUUID().toString();
        Map<String, Object> request = Map.of("serviceName", "gateway", "question", "Check latency");
        var first = persistenceService.createRunIdempotent(firstId, caller, "Check latency",
                request, key, "a".repeat(64), Instant.now().plusSeconds(60));
        var duplicate = persistenceService.createRunIdempotent(duplicateId, caller, "Check latency",
                request, key, "a".repeat(64), Instant.now().plusSeconds(60));

        assertThat(first.runId()).isEqualTo(firstId);
        assertThat(duplicate.runId()).isEqualTo(firstId);
        assertThatThrownBy(() -> persistenceService.createRunIdempotent(
                UUID.randomUUID().toString(), caller, "Different question",
                Map.of("serviceName", "gateway"), key, "b".repeat(64), Instant.now().plusSeconds(60)))
                .isInstanceOf(AgentRunConflictException.class)
                .hasMessageContaining("different request");

        AgentRunPageResponse page = queryService.listRuns("tenant-a", "user-a", null, 0, 10);
        assertThat(page.totalElements()).isEqualTo(1);
        assertThat(page.items()).singleElement().satisfies(item -> assertThat(item.runId()).isEqualTo(firstId));

        ToolExecutionContext otherTenant = caller("tenant-b", "user-a");
        String otherTenantRunId = UUID.randomUUID().toString();
        var isolated = persistenceService.createRunIdempotent(otherTenantRunId, otherTenant,
                "Check latency", request, key, "a".repeat(64), Instant.now().plusSeconds(60));
        assertThat(isolated.runId()).isEqualTo(otherTenantRunId);
        assertThat(queryService.listRuns("tenant-b", "user-a", null, 0, 10).totalElements()).isEqualTo(1);
    }

    @Test
    void runListIsOwnerScopedFilteredAndPaginated() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String one = UUID.randomUUID().toString();
        String two = UUID.randomUUID().toString();
        String three = UUID.randomUUID().toString();
        persistenceService.createRun(one, caller, "First run", Map.of());
        persistenceService.createRun(two, caller, "Second run", Map.of());
        persistenceService.createRun(three, caller, "Third run", Map.of());
        persistenceService.failRun(two, "TestFailure", "failed");

        AgentRunPageResponse firstPage = queryService.listRuns("tenant-a", "user-a", "RUNNING", 0, 1);
        AgentRunPageResponse secondPage = queryService.listRuns("tenant-a", "user-a", "RUNNING", 1, 1);
        AgentRunPageResponse otherOwner = queryService.listRuns("tenant-a", "user-b", null, 0, 20);

        assertThat(firstPage.totalElements()).isEqualTo(2);
        assertThat(firstPage.totalPages()).isEqualTo(2);
        assertThat(firstPage.items()).hasSize(1);
        assertThat(secondPage.items()).hasSize(1);
        assertThat(firstPage.items().getFirst().runId()).isNotEqualTo(secondPage.items().getFirst().runId());
        assertThat(otherOwner.totalElements()).isZero();
        assertThatThrownBy(() -> queryService.listRuns("tenant-a", "user-a", null, -1, 10))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queryService.listRuns("tenant-a", "user-a", null, 0, 101))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> queryService.listRuns("tenant-a", "user-a", "NOT_A_STATUS", 0, 10))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void retryBackoffIsDurableAndReturnsToFailedBeforeNewAttempt() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Transient upstream failure", Map.of());
        persistenceService.failRun(runId, "SocketTimeoutException", "Agent execution failed");

        lifecycleService.scheduleRetryWait(runId, 750);
        AgentRunDetailResponse waiting = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(waiting.status()).isEqualTo("RETRY_WAIT");
        assertThat(waiting.retryAt()).isNotNull();
        assertThat(waiting.events()).extracting(AgentRunEventResponse::eventType).contains("RUN_RETRY_WAIT");

        lifecycleService.completeRetryWait(runId);
        AgentRunDetailResponse ready = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(ready.status()).isEqualTo("FAILED");
        assertThat(ready.events()).extracting(AgentRunEventResponse::eventType).contains("RUN_RETRY_READY");
    }


    @Test
    void completionCannotOverwriteConcurrentCancellation() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Cancel before completion", Map.of());
        assertThat(lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId())).isTrue();
        assertThatThrownBy(() -> persistenceService.completeRun(runId, "This must not win"))
                .isInstanceOf(RunCancelledException.class);
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("CANCELLED");
        assertThat(detail.finalAnswer()).isNull();
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_CANCEL_REQUESTED", "RUN_CANCELLED").doesNotContain("RUN_SUCCEEDED");
    }

    @Test
    void completionUsesPersistedDeadlineEvenIfCallerDeadlineIsStale() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Deadline race", Map.of());
        persistenceService.setRunDeadline(runId, Instant.now().minusSeconds(1));
        assertThatThrownBy(() -> persistenceService.completeRun(runId, "Late answer"))
                .isInstanceOf(RunTimedOutException.class);
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("TIMED_OUT");
        assertThat(detail.finalAnswer()).isNull();
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_TIMED_OUT").doesNotContain("RUN_SUCCEEDED");
    }

    @Test
    void cannotStartNewStepAfterCancellationHasBeenRequested() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Cancel before tool", Map.of());
        lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId());
        assertThatThrownBy(() -> persistenceService.startStep(
                runId, "TOOL", "query_service_metrics", Map.of()))
                .isInstanceOf(AgentRunConflictException.class);
    }

    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void retryRunCreationAndLineageAreAtomic() {
        ToolExecutionContext caller = caller("tenant-atomic-test", "user-atomic");
        String failedId = UUID.randomUUID().toString();
        String retryId = UUID.randomUUID().toString();
        persistenceService.createRun(failedId, caller, "Atomic retry", Map.of());
        persistenceService.failRun(failedId, "TransientFailure", "failed");
        lifecycleService.scheduleRetryWait(failedId, 5000);
        assertThat(lifecycleService.createRetryRun(retryId, failedId, caller, "Atomic retry",
                Map.of("serviceName", "gateway"), Instant.now().plusSeconds(60), null, null)).isEqualTo(2);
        AgentRunDetailResponse retry = queryService.getRunDetail(retryId, caller.tenantId(), caller.userId());
        assertThat(retry.status()).isEqualTo("RUNNING");
        assertThat(retry.retryOfRunId()).isEqualTo(failedId);
        assertThat(retry.deadlineAt()).isNotNull();
        AgentRunDetailResponse retryParent = queryService.getRunDetail(
                failedId, caller.tenantId(), caller.userId());
        assertThat(retryParent.status()).isEqualTo("FAILED");
        assertThat(retryParent.retryAt()).isNull();
        assertThat(retryParent.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_RETRY_WAIT", "RUN_RETRY_READY");

        String parallelRetryId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> lifecycleService.createRetryRun(parallelRetryId, failedId, caller,
                "Parallel retry", Map.of(), Instant.now().plusSeconds(60), null, null))
                .isInstanceOf(AgentRunConflictException.class)
                .hasMessageContaining("still active");
        assertThatThrownBy(() -> queryService.getRunDetail(
                parallelRetryId, caller.tenantId(), caller.userId()))
                .isInstanceOf(AgentRunNotFoundException.class);

        String invalidParent = UUID.randomUUID().toString();
        String orphanCandidate = UUID.randomUUID().toString();
        persistenceService.createRun(invalidParent, caller, "Still running", Map.of());
        assertThatThrownBy(() -> lifecycleService.createRetryRun(orphanCandidate, invalidParent, caller,
                "Must rollback", Map.of(), Instant.now().plusSeconds(60), null, null))
                .isInstanceOf(AgentRunConflictException.class);
        assertThatThrownBy(() -> queryService.getRunDetail(orphanCandidate, caller.tenantId(), caller.userId()))
                .isInstanceOf(AgentRunNotFoundException.class);
        persistenceService.failRun(retryId, "TEST_CLEANUP", "test cleanup");
        persistenceService.failRun(invalidParent, "TEST_CLEANUP", "test cleanup");
    }

    @Test
    void startupRecoveryFailsInterruptedRetryBackoff() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Interrupted backoff", Map.of());
        persistenceService.failRun(runId, "SocketTimeoutException", "failed");
        lifecycleService.scheduleRetryWait(runId, 5000);
        assertThat(lifecycleService.recoverAbandonedRuns()).isEqualTo(1);
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("FAILED");
        assertThat(detail.errorCode()).isEqualTo("PROCESS_RESTARTED");
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_RETRY_WAIT", "RUN_RECOVERY_FAILED");
    }


    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void retryWaitCanBeCancelledWithoutLaunchingAnotherAttempt() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Cancel retry wait", Map.of());
        persistenceService.failRun(runId, "SocketTimeoutException", "failed");
        lifecycleService.scheduleRetryWait(runId, 5000);

        assertThat(lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId())).isTrue();
        String retryId = UUID.randomUUID().toString();
        assertThatThrownBy(() -> lifecycleService.createRetryRun(retryId, runId, caller,
                "Cancelled retry", Map.of(), Instant.now().plusSeconds(60), null, null))
                .isInstanceOf(RunCancelledException.class);
        assertThatThrownBy(() -> queryService.getRunDetail(retryId, caller.tenantId(), caller.userId()))
                .isInstanceOf(AgentRunNotFoundException.class);
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("CANCELLED");
    }

    @Test
    void recoveryHonorsPersistedCancelRequest() {
        ToolExecutionContext caller = caller("tenant-a", "user-a");
        String runId = UUID.randomUUID().toString();
        persistenceService.createRun(runId, caller, "Cancel before process restart", Map.of());
        lifecycleService.requestCancel(runId, caller.tenantId(), caller.userId());

        assertThat(lifecycleService.recoverAbandonedRuns()).isEqualTo(1);
        AgentRunDetailResponse detail = queryService.getRunDetail(runId, caller.tenantId(), caller.userId());
        assertThat(detail.status()).isEqualTo("CANCELLED");
        assertThat(detail.events()).extracting(AgentRunEventResponse::eventType)
                .contains("RUN_CANCEL_REQUESTED", "RUN_CANCELLED")
                .doesNotContain("RUN_RECOVERY_FAILED");
    }


    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void concurrentRetryRequestsSerializeToOneActiveAttempt() throws Exception {
        ToolExecutionContext caller = caller("tenant-concurrent-retry", "user-concurrent");
        String parentId = UUID.randomUUID().toString();
        persistenceService.createRun(parentId, caller, "Concurrent retry", Map.of());
        persistenceService.failRun(parentId, "TransientFailure", "failed");

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> first = pool.submit(() -> {
                start.await();
                try {
                    lifecycleService.createRetryRun(UUID.randomUUID().toString(), parentId, caller,
                            "Concurrent retry", Map.of(), Instant.now().plusSeconds(60), null, null);
                    return true;
                } catch (AgentRunConflictException conflict) {
                    return false;
                }
            });
            Future<Boolean> second = pool.submit(() -> {
                start.await();
                try {
                    lifecycleService.createRetryRun(UUID.randomUUID().toString(), parentId, caller,
                            "Concurrent retry", Map.of(), Instant.now().plusSeconds(60), null, null);
                    return true;
                } catch (AgentRunConflictException conflict) {
                    return false;
                }
            });
            start.countDown();
            boolean firstCreated = first.get(15, TimeUnit.SECONDS);
            boolean secondCreated = second.get(15, TimeUnit.SECONDS);
            assertThat(firstCreated ^ secondCreated).isTrue();

            AgentRunPageResponse active = queryService.listRuns(
                    caller.tenantId(), caller.userId(), "RUNNING", 0, 10);
            assertThat(active.totalElements()).isEqualTo(1);
            persistenceService.failRun(active.items().getFirst().runId(), "TEST_CLEANUP", "test cleanup");
        } finally {
            pool.shutdownNow();
        }
    }


    @Test
    void atomicallyQueuesOutboxAndFencesExpiredWorkerAfterReclaim() {
        ToolExecutionContext caller = caller("tenant-distributed", "user-distributed");
        String runId = submitService.submit(caller, "gateway", "Check latency", 30,
                Instant.now().plusSeconds(300), null).runId();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_outbox WHERE aggregate_id=? AND status='PENDING'",
                Integer.class, runId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_message WHERE run_id=? AND role='USER'",
                Integer.class, runId)).isEqualTo(1);

        String oldOwner = "worker-old";
        Long oldToken = leaseService.claim(runId, oldOwner, Duration.ofSeconds(30));
        assertThat(oldToken).isEqualTo(1L);

        jdbc.update("UPDATE agent_run SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?",
                runId);
        WorkerLeaseContext.bind(runId, oldOwner, oldToken);
        try {
            assertThatThrownBy(() -> persistenceService.startStep(runId, "LLM", "stale-write", Map.of()))
                    .isInstanceOf(AgentRunConflictException.class);
        } finally {
            WorkerLeaseContext.clear();
        }

        jdbc.update("UPDATE agent_run SET status='QUEUED',lease_owner=NULL,lease_until=NULL,tenant_slot_acquired=0 WHERE run_id=?", runId);
        jdbc.update("UPDATE agent_tenant_runtime_limit SET running_count=0 WHERE tenant_id='tenant-distributed'");
        String newOwner = "worker-new";
        Long newToken = leaseService.claim(runId, newOwner, Duration.ofSeconds(30));
        assertThat(newToken).isEqualTo(2L);

        WorkerLeaseContext.bind(runId, oldOwner, oldToken);
        try {
            assertThatThrownBy(() -> persistenceService.startStep(runId, "LLM", "old-token-write", Map.of()))
                    .isInstanceOf(AgentRunConflictException.class);
        } finally {
            WorkerLeaseContext.clear();
        }

        WorkerLeaseContext.bind(runId, newOwner, newToken);
        try {
            persistenceService.completeRun(runId, "fenced worker completed");
        } finally {
            WorkerLeaseContext.clear();
        }
        leaseService.release(runId, newOwner, newToken);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("SUCCEEDED");
        assertThat(jdbc.queryForObject("SELECT lease_owner FROM agent_run WHERE run_id=?", String.class, runId))
                .isNull();
    }


    @Test
    void expiredWorkerLeaseFailsRunningStepAndRedrivesOutbox() {
        ToolExecutionContext caller = caller("tenant-recovery", "user-recovery");
        String runId = submitService.submit(caller, "gateway", "Check lease recovery", 30,
                Instant.now().plusSeconds(300), null).runId();
        String owner = "worker-expired";
        Long token = leaseService.claim(runId, owner, Duration.ofSeconds(30));
        WorkerLeaseContext.bind(runId, owner, token);
        try {
            persistenceService.startStep(runId, "LLM", "chat_completion", Map.of());
        } finally {
            WorkerLeaseContext.clear();
        }

        jdbc.update("UPDATE agent_run SET lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?",
                runId);
        jdbc.update("UPDATE agent_outbox SET status='PUBLISHED',published_at=CURRENT_TIMESTAMP(6) WHERE aggregate_id=?",
                runId);
        new AgentRunLeaseRecovery(jdbc).recoverExpiredLeases();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT recovery_count FROM agent_run WHERE run_id=?", Integer.class, runId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_step WHERE run_id=?", String.class, runId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_outbox WHERE aggregate_id=?", String.class, runId))
                .isEqualTo("PENDING");
        assertThat(leaseService.claim(runId, "worker-recovered", Duration.ofSeconds(30))).isEqualTo(2L);
    }



    @Test
    void exhaustedWorkerLeaseRecoveryFailsRunInsteadOfInfiniteRedelivery() {
        ToolExecutionContext caller = caller("tenant-recovery-exhausted","user-recovery");
        String runId = submitService.submit(caller,"gateway","exhausted recovery",30,
                Instant.now().plusSeconds(300),null).runId();
        assertThat(leaseService.claim(runId,"worker-dead",Duration.ofSeconds(30))).isEqualTo(1L);
        jdbc.update("UPDATE agent_run SET recovery_count=5,lease_until=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?",runId);

        new AgentRunLeaseRecovery(jdbc,5).recoverExpiredLeases();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,runId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT error_code FROM agent_run WHERE run_id=?",String.class,runId))
                .isEqualTo("WORKER_RECOVERY_EXHAUSTED");
        assertThat(jdbc.queryForObject("SELECT running_count FROM agent_tenant_runtime_limit WHERE tenant_id=?",
                Integer.class,caller.tenantId())).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE run_id=? AND event_type='RUN_FAILED'",
                Integer.class,runId)).isEqualTo(1);
    }

    @Test
    void durableRetryWaitIsDispatchedThroughOutbox() {
        ToolExecutionContext caller = caller("tenant-durable-retry", "user-retry");
        String runId = submitService.submit(caller, "gateway", "Check retry", 30,
                Instant.now().plusSeconds(300), null).runId();
        Long token = leaseService.claim(runId, "worker-retry", Duration.ofSeconds(30));
        assertThat(token).isEqualTo(1L);

        assertThat(retryService.scheduleRetry(runId, "worker-retry", token, 1000, 2, "LlmInvocationException"))
                .isTrue();
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("RETRY_WAIT");
        assertThat(jdbc.queryForObject("SELECT execution_retry_count FROM agent_run WHERE run_id=?", Integer.class, runId))
                .isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT retry_count FROM agent_run WHERE run_id=?",Integer.class,runId))
                .isZero();
        assertThat(jdbc.queryForObject("SELECT running_count FROM agent_tenant_runtime_limit WHERE tenant_id=?",
                Integer.class, caller.tenantId())).isZero();

        jdbc.update("UPDATE agent_run SET retry_at=TIMESTAMPADD(SECOND,-1,CURRENT_TIMESTAMP(6)) WHERE run_id=?", runId);
        new AgentRunRetryScheduler(jdbc).dispatchDueRetries();

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?", String.class, runId))
                .isEqualTo("QUEUED");
        assertThat(jdbc.queryForObject("SELECT status FROM agent_outbox WHERE aggregate_id=?", String.class, runId))
                .isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE run_id=? AND event_type='RUN_RETRY_READY'",
                Integer.class, runId)).isEqualTo(1);
    }


    @Test
    void tenantQueueAdmissionReturns429WhenTenantBacklogIsFull() {
        AgentRunSubmitService tenantLimited = new AgentRunSubmitService(jdbc,testJsonMapper,2,1,10);
        ToolExecutionContext tenant = caller("tenant-queue-cap","user-cap");
        tenantLimited.submit(tenant,"gateway","first",30,Instant.now().plusSeconds(300),null);
        assertThatThrownBy(() -> tenantLimited.submit(tenant,"gateway","second",30,
                Instant.now().plusSeconds(300),null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Tenant task queue is full");
    }

    @Test
    void globalQueueAdmissionReturns503WhenGlobalBacklogIsFull() {
        AgentRunSubmitService globalLimited = new AgentRunSubmitService(jdbc,testJsonMapper,2,10,1);
        globalLimited.submit(caller("tenant-global-one","user-one"),"gateway","first",30,
                Instant.now().plusSeconds(300),null);
        assertThatThrownBy(() -> globalLimited.submit(caller("tenant-global-two","user-two"),"gateway","second",30,
                Instant.now().plusSeconds(300),null))
                .isInstanceOf(ResponseStatusException.class)
                .hasMessageContaining("Agent task queue is full");
    }

    @Test
    void tenantConcurrencyLimitDefersExcessWorkerClaims() {
        ToolExecutionContext caller = caller("tenant-quota", "user-quota");
        String first = submitService.submit(caller,"gateway","first",30,Instant.now().plusSeconds(300),null).runId();
        String second = submitService.submit(caller,"gateway","second",30,Instant.now().plusSeconds(300),null).runId();
        String third = submitService.submit(caller,"gateway","third",30,Instant.now().plusSeconds(300),null).runId();

        assertThat(leaseService.claim(first,"worker-1",Duration.ofSeconds(30))).isEqualTo(1L);
        assertThat(leaseService.claim(second,"worker-2",Duration.ofSeconds(30))).isEqualTo(1L);
        assertThat(leaseService.claim(third,"worker-3",Duration.ofSeconds(30))).isNull();
        assertThat(jdbc.queryForObject("SELECT running_count FROM agent_tenant_runtime_limit WHERE tenant_id=?",
                Integer.class,caller.tenantId())).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,third))
                .isEqualTo("QUEUED");
    }


    @Test
    void brokerDeadLetterIsArchivedAndQueuedRunFails() {
        ToolExecutionContext caller = caller("tenant-broker-dlq","user-broker-dlq");
        String runId = submitService.submit(caller,"gateway","broker delivery failure",30,
                Instant.now().plusSeconds(300),null).runId();

        new AgentRabbitDeadLetterListener(jdbc).archive(runId);

        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,runId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT error_code FROM agent_run WHERE run_id=?",String.class,runId))
                .isEqualTo("BROKER_DELIVERY_EXHAUSTED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_broker_dead_letter WHERE run_id=?",
                Integer.class,runId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE run_id=? AND event_payload->>'$.reason'='BROKER_DELIVERY_EXHAUSTED'",
                Integer.class,runId)).isEqualTo(1);
    }

    @Test
    void outboxPublishPoisonRecordIsPersistedInDeadLetter() {
        ToolExecutionContext caller = caller("tenant-outbox-dlq","user-outbox");
        String runId = submitService.submit(caller,"gateway","publish failure",30,
                Instant.now().plusSeconds(300),null).runId();
        String outboxId=jdbc.queryForObject("SELECT outbox_id FROM agent_outbox WHERE aggregate_id=?",
                String.class,runId);

        outboxFailureService.recordFailure(outboxId,"AmqpConnectException",1);

        assertThat(jdbc.queryForObject("SELECT status FROM agent_outbox WHERE outbox_id=?",
                String.class,outboxId)).isEqualTo("DEAD");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_outbox_dead_letter WHERE outbox_id=?",
                Integer.class,outboxId)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM agent_run WHERE run_id=?",String.class,runId))
                .isEqualTo("FAILED");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_event WHERE run_id=? AND event_type='OUTBOX_DEAD_LETTERED'",
                Integer.class,runId)).isEqualTo(1);
    }

    @Test
    void queuedSubmissionUsesCallerScopedIdempotency() {
        ToolExecutionContext caller = caller("tenant-idem", "user-idem");
        Instant deadline = Instant.now().plusSeconds(300);
        AgentRunSubmitService.Submission first = submitService.submit(
                caller, "gateway", "Check latency", 30, deadline, "async-key-1");
        AgentRunSubmitService.Submission replay = submitService.submit(
                caller, "gateway", "Check latency", 30, deadline.plusSeconds(10), "async-key-1");

        assertThat(first.replay()).isFalse();
        assertThat(replay.replay()).isTrue();
        assertThat(replay.runId()).isEqualTo(first.runId());
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_run WHERE run_id=?",
                Integer.class, first.runId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM agent_outbox WHERE aggregate_id=?",
                Integer.class, first.runId())).isEqualTo(1);
    }

    private ToolExecutionContext caller(String tenantId, String userId) {
        return new ToolExecutionContext(
                tenantId, userId, "test", Set.of("OPS_METRICS_READ"),
                Set.of("default"), Set.of("gateway"), 30, "test-task");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class JacksonTestConfiguration {
        @Bean
        JsonMapper testJsonMapper() {
            return JsonMapper.builder().build();
        }
    }
}
