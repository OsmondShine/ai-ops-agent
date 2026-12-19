package com.example.aiops.agent.runtime;

import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunPersistenceService;
import com.example.aiops.persistence.AgentRunPersistenceService.StepRef;
import com.example.aiops.persistence.AgentRunLifecycleService;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.OpsAiTools;
import com.example.aiops.tool.ToolExecutor;
import com.example.aiops.tool.ToolRegistry;
import com.example.aiops.tool.ToolRiskLevel;
import com.example.aiops.security.ApprovalGrant;
import com.example.aiops.security.ApprovalRequiredException;
import com.example.aiops.security.ApprovalService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@Service
public class AgentExecutionEngine {
    private final LlmClient llmClient;
    private final ToolExecutor toolExecutor;
    private final ToolRegistry toolRegistry;
    private final OpsAiTools opsAiTools;
    private final AgentRunPersistenceService persistence;
    private final AgentRunLifecycleService lifecycle;
    private final AgentProperties properties;
    private final ToolResultSanitizer sanitizer;
    private final JsonMapper jsonMapper;
    private final ExecutorService llmExecutor;
    private final ApprovalService approvalService;

    public AgentExecutionEngine(LlmClient llmClient, ToolExecutor toolExecutor,
            ToolRegistry toolRegistry, OpsAiTools opsAiTools,
            AgentRunPersistenceService persistence, AgentRunLifecycleService lifecycle, AgentProperties properties,
            ToolResultSanitizer sanitizer, JsonMapper jsonMapper,
            @Qualifier("llmCallExecutor") ExecutorService llmExecutor) {
        this(llmClient, toolExecutor, toolRegistry, opsAiTools, persistence, lifecycle, properties,
                sanitizer, jsonMapper, llmExecutor, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public AgentExecutionEngine(LlmClient llmClient, ToolExecutor toolExecutor,
            ToolRegistry toolRegistry, OpsAiTools opsAiTools,
            AgentRunPersistenceService persistence, AgentRunLifecycleService lifecycle, AgentProperties properties,
            ToolResultSanitizer sanitizer, JsonMapper jsonMapper,
            @Qualifier("llmCallExecutor") ExecutorService llmExecutor, ApprovalService approvalService) {
        this.llmClient = llmClient;
        this.toolExecutor = toolExecutor;
        this.toolRegistry = toolRegistry;
        this.opsAiTools = opsAiTools;
        this.persistence = persistence;
        this.lifecycle = lifecycle;
        this.properties = properties;
        this.sanitizer = sanitizer;
        this.jsonMapper = jsonMapper;
        this.llmExecutor = llmExecutor;
        this.approvalService = approvalService;
    }

    public String execute(String runId, ToolExecutionContext context, String systemPrompt,
                          String userPrompt, Instant startedAt) {
        return execute(runId, context, systemPrompt, userPrompt, startedAt,
                startedAt.plusSeconds(properties.getMaxExecutionSeconds()));
    }

    public String execute(String runId, ToolExecutionContext context, String systemPrompt,
                          String userPrompt, Instant startedAt, Instant deadline) {
        List<AgentMessage> messages = new ArrayList<>();
        messages.add(AgentMessage.system(systemPrompt));
        messages.add(AgentMessage.user(userPrompt));
        Set<String> callIds = new HashSet<>();
        Set<String> fingerprints = new HashSet<>();
        int totalToolCalls = 0;
        long totalTokens = 0;

        for (int iteration = 1; iteration <= properties.getMaxLlmIterations(); iteration++) {
            lifecycle.checkpoint(runId, deadline);
            if (messages.size() > properties.getMaxMessages()) {
                throw new IllegalStateException("Agent message budget exceeded");
            }
            StepRef llmStep = persistence.startStep(runId, "LLM", "chat_completion",
                    Map.of("iteration", iteration, "messageCount", messages.size()));
            LlmResponse response;
            try {
                response = callLlm(new LlmRequest(List.copyOf(messages), context), deadline);
            } catch (RuntimeException ex) {
                persistence.failStep(llmStep, ex.getClass().getSimpleName(), "LLM request failed");
                throw new LlmInvocationException("LLM provider invocation failed", ex);
            }
            try {
                lifecycle.checkpoint(runId, deadline);
            } catch (RuntimeException ex) {
                persistence.failStep(llmStep, ex.getClass().getSimpleName(), "Run lifecycle checkpoint failed");
                throw ex;
            }

            List<ToolCall> normalizedCalls = normalizeCalls(response.toolCalls(), runId, iteration);
            int turnTokens = resolveTokens(response, messages);
            totalTokens += turnTokens;
            List<Map<String,Object>> persistedCalls = persistedCalls(normalizedCalls);
            persistence.appendAssistantMessage(runId, response.content(), persistedCalls,
                    "spring-ai-openai-compatible", response.model(), response.finishReason(),
                    response.promptTokens(), response.completionTokens(), turnTokens,
                    response.totalTokens() == null);
            messages.add(AgentMessage.assistant(response.content(), normalizedCalls));

            if (totalTokens > properties.getMaxTotalTokens()) {
                persistence.completeStep(llmStep, Map.of("iteration", iteration,
                        "tokenBudgetExceeded", true, "turnTokens", turnTokens));
                throw new IllegalStateException("Agent token budget exceeded");
            }
            if (normalizedCalls.isEmpty()) {
                persistence.completeStep(llmStep, Map.of("iteration", iteration,
                        "model", safe(response.model()), "turnTokens", turnTokens, "toolCalls", 0));
                String answer = response.content().isBlank() ? "模型没有返回文本内容。" : response.content();
                lifecycle.checkpoint(runId, deadline);
                persistence.completeRun(runId, answer);
                return answer;
            }
            persistence.completeStep(llmStep, Map.of("iteration", iteration,
                    "model", safe(response.model()), "turnTokens", turnTokens,
                    "toolCalls", normalizedCalls.size()));

            for (ToolCall call : normalizedCalls) {
                if (++totalToolCalls > properties.getMaxToolCalls()) {
                    throw new IllegalStateException("Agent tool-call budget exceeded");
                }
                if (!callIds.add(call.id())) {
                    rejectCall(runId, messages, call, "Duplicate tool call id rejected");
                    continue;
                }
                if (call.name() == null || !opsAiTools.exposedToolNames().contains(call.name())) {
                    rejectCall(runId, messages, call, "Tool is not exposed to this Agent");
                    continue;
                }

                Map<String,Object> arguments;
                try {
                    arguments = parseArguments(call.argumentsJson());
                    opsAiTools.validateModelArguments(call.name(), arguments);
                } catch (RuntimeException ex) {
                    rejectCall(runId, messages, call, "Tool arguments failed runtime validation");
                    continue;
                }

                String fingerprint = fingerprint(call.name(), arguments);
                if (!fingerprints.add(fingerprint)) {
                    rejectCall(runId, messages, call, "Repeated identical tool call rejected");
                    continue;
                }

                AgentTool tool;
                try {
                    tool = toolRegistry.getRequired(call.name());
                } catch (RuntimeException ex) {
                    rejectCall(runId, messages, call, "Tool is not registered");
                    continue;
                }
                if (tool.descriptor().riskLevel() != ToolRiskLevel.READ_ONLY && approvalService == null) {
                    throw new SecurityException("Approval governance is unavailable; non-read-only tools are disabled");
                }

                String result;
                try {
                    lifecycle.checkpoint(runId, deadline);
                    Map<String,Object> raw;
                    if (tool.descriptor().riskLevel() == ToolRiskLevel.READ_ONLY) {
                        raw = toolExecutor.execute(call.name(), arguments, context, call.id());
                    } else {
                        String bindingId = approvalBindingId(runId, call.name(), fingerprint);
                        ApprovalGrant grant = approvalService.authorizeOrRequest(runId, context, bindingId,
                                tool.descriptor(), arguments);
                        raw = toolExecutor.execute(call.name(), arguments, context, call.id(), bindingId, grant);
                    }
                    lifecycle.checkpoint(runId, deadline);
                    result = sanitizer.sanitize(raw, properties.getMaxToolResultBytes());
                } catch (ApprovalRequiredException ex) {
                    throw ex;
                } catch (com.example.aiops.persistence.RunCancelledException
                         | com.example.aiops.persistence.RunTimedOutException ex) {
                    throw ex;
                } catch (SecurityException ex) {
                    result = sanitizer.sanitize(Map.of("ok", false,
                            "error", "Tool call denied by runtime policy"), properties.getMaxToolResultBytes());
                    persistence.appendToolMessage(runId, call.id(), call.name(), result);
                    messages.add(AgentMessage.tool(call.id(), call.name(), result));
                    throw ex;
                } catch (RuntimeException ex) {
                    result = sanitizer.sanitize(Map.of("ok", false,
                            "error", "Tool execution failed",
                            "errorType", ex.getClass().getSimpleName()), properties.getMaxToolResultBytes());
                }
                persistence.appendToolMessage(runId, call.id(), call.name(), result);
                messages.add(AgentMessage.tool(call.id(), call.name(), result));
                if (messages.size() > properties.getMaxMessages()) {
                    throw new IllegalStateException("Agent message budget exceeded");
                }
            }
        }
        throw new IllegalStateException("Agent LLM iteration budget exceeded");
    }

    private LlmResponse callLlm(LlmRequest request, Instant deadline) {
        long remaining = Duration.between(Instant.now(), deadline).toMillis();
        if (remaining <= 0) throw new IllegalStateException("Agent execution deadline exceeded");
        long timeout = Math.min(remaining, TimeUnit.SECONDS.toMillis(properties.getMaxLlmCallSeconds()));
        Future<LlmResponse> future;
        try { future = llmExecutor.submit(() -> llmClient.complete(request)); }
        catch (RejectedExecutionException ex) { throw new IllegalStateException("LLM executor is saturated", ex); }
        try { return future.get(timeout, TimeUnit.MILLISECONDS); }
        catch (TimeoutException ex) {
            future.cancel(true);
            throw new IllegalStateException("LLM request timed out", ex);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("LLM request interrupted", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            if (cause instanceof RuntimeException runtime) throw runtime;
            throw new IllegalStateException("LLM request failed", cause);
        }
    }

    private Map<String,Object> parseArguments(String json) {
        if (json == null || json.isBlank()) return Map.of();
        if (json.getBytes(StandardCharsets.UTF_8).length > properties.getMaxToolCallArgumentsBytes()) {
            throw new IllegalArgumentException("Tool arguments too large");
        }
        try {
            JsonNode node = jsonMapper.readTree(json);
            if (node == null || !node.isObject()) throw new IllegalArgumentException("Arguments must be a JSON object");
            @SuppressWarnings("unchecked")
            Map<String,Object> args = (Map<String,Object>) jsonMapper.convertValue(node, Map.class);
            return args;
        } catch (JacksonException ex) {
            throw new IllegalArgumentException("Invalid tool argument JSON", ex);
        }
    }

    private void rejectCall(String runId, List<AgentMessage> messages, ToolCall call, String reason) {
        String name = call.name() == null || call.name().isBlank() ? "invalid_tool_call" : call.name();
        int bytes = call.argumentsJson() == null ? 0 : call.argumentsJson().getBytes(StandardCharsets.UTF_8).length;
        StepRef step = persistence.startStep(runId, "TOOL", name,
                Map.of("argumentBytes", bytes), call.id());
        persistence.failStep(step, "ToolCallRejected", "Tool call rejected by runtime");
        String result = sanitizer.sanitize(Map.of("ok", false, "error", reason),
                properties.getMaxToolResultBytes());
        persistence.appendToolMessage(runId, call.id(), name, result);
        messages.add(AgentMessage.tool(call.id(), name, result));
    }

    private List<ToolCall> normalizeCalls(List<ToolCall> calls, String runId, int iteration) {
        List<ToolCall> normalized = new ArrayList<>();
        for (int i = 0; i < calls.size(); i++) {
            ToolCall call = calls.get(i);
            String id = call.id() == null || call.id().isBlank()
                    ? runId + "-it" + iteration + "-tc" + i : call.id();
            normalized.add(new ToolCall(id, call.type(), call.name(), call.argumentsJson()));
        }
        return normalized;
    }

    private List<Map<String,Object>> persistedCalls(List<ToolCall> calls) {
        List<Map<String,Object>> persisted = new ArrayList<>();
        for (ToolCall call : calls) {
            Map<String,Object> item = new LinkedHashMap<>();
            item.put("id", call.id());
            item.put("type", call.type());
            item.put("name", call.name());
            try {
                item.put("arguments", sanitizer.sanitizeJson(
                        call.argumentsJson() == null ? "{}" : call.argumentsJson(),
                        properties.getMaxToolCallArgumentsBytes()));
            } catch (RuntimeException ex) {
                item.put("arguments", "{\"redacted\":true,\"invalid\":true}");
            }
            persisted.add(item);
        }
        return persisted;
    }

    private int resolveTokens(LlmResponse response, List<AgentMessage> messages) {
        if (response.totalTokens() != null && response.totalTokens() >= 0) return response.totalTokens();
        int chars = response.content().length();
        for (AgentMessage message : messages) chars += message.content().length();
        for (ToolCall call : response.toolCalls()) chars += call.argumentsJson() == null ? 0 : call.argumentsJson().length();
        return Math.max(1, (chars + 3) / 4);
    }

    private String approvalBindingId(String runId, String toolName, String argumentFingerprint) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    (runId + "\n" + toolName + "\n" + argumentFingerprint).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable for approval binding", ex);
        }
    }

    private String fingerprint(String name, Map<String,Object> arguments) {
        try {
            String canonical = jsonMapper.writeValueAsString(new java.util.TreeMap<>(arguments));
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(
                    (name + "\n" + canonical).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (JacksonException | java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Cannot fingerprint tool arguments", ex);
        }
    }

    private String safe(String value) { return value == null || value.isBlank() ? "unknown" : value; }
}
