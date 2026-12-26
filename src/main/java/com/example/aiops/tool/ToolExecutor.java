package com.example.aiops.tool;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.persistence.AgentRunPersistenceService;
import com.example.aiops.security.ApprovalGrant;
import com.example.aiops.security.SecurityAuditService;
import com.example.aiops.persistence.AgentRunPersistenceService.StepRef;
import com.example.aiops.util.OpsLogContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

@Service
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ToolRegistry registry;
    private final ExecutorService toolExecutor;
    private final AgentRunPersistenceService persistenceService;
    private final SecurityAuditService securityAudit;

    @Autowired
    public ToolExecutor(ToolRegistry registry, @Qualifier("toolCallExecutor") ExecutorService toolExecutor,
                        AgentRunPersistenceService persistenceService, SecurityAuditService securityAudit) {
        this.registry = registry;
        this.toolExecutor = toolExecutor;
        this.persistenceService = persistenceService;
        this.securityAudit = securityAudit;
    }

    /**
     * Kept for lightweight unit tests that exercise the executor without a database.
     * Spring uses the @Autowired constructor and always enables persistence.
     */
    ToolExecutor(ToolRegistry registry, ExecutorService toolExecutor) {
        this.registry = registry;
        this.toolExecutor = toolExecutor;
        this.persistenceService = null;
        this.securityAudit = null;
    }

    public Map<String, Object> execute(String toolName,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        return execute(toolName, arguments, context, null);
    }

    public Map<String, Object> execute(String toolName,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context,
                                       String toolCallId) {
        return execute(toolName, arguments, context, toolCallId, null);
    }

    public Map<String, Object> execute(String toolName,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context,
                                       String toolCallId,
                                       ApprovalGrant approvalGrant) {
        return execute(toolName, arguments, context, toolCallId, toolCallId, approvalGrant);
    }

    public Map<String, Object> execute(String toolName,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context,
                                       String toolCallId,
                                       String approvalBindingId,
                                       ApprovalGrant approvalGrant) {
        AgentTool tool = registry.getRequired(toolName);
        ToolDescriptor descriptor = tool.descriptor();
        final Map<String, Object> effectiveArguments = clampLookback(arguments, context);

        if (descriptor.riskLevel() != ToolRiskLevel.READ_ONLY
                && (approvalGrant == null || !approvalGrant.matches(context.taskId(), approvalBindingId, toolName))) {
            log.error("Blocked non read-only tool without exact approval grant: name={}, taskId={}, risk={}",
                    toolName, context.taskId(), descriptor.riskLevel());
            throw new SecurityException("A matching human approval is required for tool: " + toolName);
        }

        if (!context.permissions().containsAll(descriptor.requiredPermissions())) {
            log.warn("Permission denied: name={}, taskId={}, tenant={}, required={}, granted={}",
                    toolName, context.taskId(), context.tenantId(),
                    descriptor.requiredPermissions(), context.permissions());
            if (securityAudit != null) {
                securityAudit.append(context.tenantId(), context.userId(), "TOOL_PERMISSION_DENIED",
                        toolName, Map.of("requiredPermissions", descriptor.requiredPermissions().stream().sorted().toList()));
            }
            throw new SecurityException("Permission denied for tool: " + toolName);
        }

        log.info("Tool start: name={}, taskId={}, tenant={}, user={}, env={}, argumentNames={}, argumentCount={}",
                toolName, context.taskId(), context.tenantId(), context.userId(),
                context.environment(), arguments.keySet().stream().sorted().toList(), arguments.size());
        log.debug("Tool descriptor: name={}, timeoutMs={}, requiredPermissions={}",
                toolName, descriptor.timeout().toMillis(), descriptor.requiredPermissions());

        // Persist only argument metadata here. Tool arguments can contain search terms or
        // operational identifiers that should not be copied into the durable execution log.
        Map<String, Object> safeInput = Map.of(
                "argumentNames", arguments.keySet().stream().sorted().toList(),
                "argumentCount", arguments.size());
        StepRef step = persistenceService == null ? null
                : persistenceService.startStep(context.taskId(), "TOOL", toolName, safeInput, toolCallId);
        Instant startedAt = Instant.now();
        Map<String, String> mdc = OpsLogContext.snapshot();

        Future<Map<String, Object>> future;
        try {
            future = toolExecutor.submit(() -> {
                OpsLogContext.restore(mdc);
                try {
                    return tool.execute(effectiveArguments, context);
                } finally {
                    OpsLogContext.clear();
                }
            });
        } catch (RejectedExecutionException ex) {
            failStep(step, ex);
            log.error("Tool rejected, executor saturated: name={}, taskId={}", toolName, context.taskId());
            throw new ToolExecutionException(toolName, "Tool executor is saturated", ex);
        }

        try {
            Map<String, Object> result = future.get(descriptor.timeout().toMillis(),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            if (step != null) {
                // Do not persist raw tool output: logs and operational payloads may contain sensitive data.
                persistenceService.completeStep(step, Map.of(
                        "resultKeys", result == null ? 0 : result.size(),
                        "resultType", result == null ? "null" : "object"));
            }
            log.info("Tool success: name={}, taskId={}, tenant={}, elapsedMs={}, resultKeys={}",
                    toolName, context.taskId(), context.tenantId(),
                    Duration.between(startedAt, Instant.now()).toMillis(),
                    result == null ? 0 : result.size());
            return result;
        } catch (TimeoutException ex) {
            future.cancel(true);
            failStep(step, ex);
            log.warn("Tool timeout: name={}, taskId={}, tenant={}, timeoutMs={}",
                    toolName, context.taskId(), context.tenantId(), descriptor.timeout().toMillis());
            throw new ToolExecutionException(toolName, "Tool timed out", ex);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            failStep(step, ex);
            log.warn("Tool interrupted: name={}, taskId={}, tenant={}",
                    toolName, context.taskId(), context.tenantId());
            throw new ToolExecutionException(toolName, "Tool execution interrupted", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            failStep(step, cause);
            log.warn("Tool failed: name={}, taskId={}, tenant={}, elapsedMs={}, reason={}",
                    toolName, context.taskId(), context.tenantId(),
                    Duration.between(startedAt, Instant.now()).toMillis(), cause.toString());
            log.debug("Tool failure detail: name={}, taskId={}", toolName, context.taskId(), cause);
            throw new ToolExecutionException(toolName, "Tool execution failed", cause);
        }
    }

    /**
     * 工具说明里 lookbackMinutes 写的是 1~120，但本次诊断请求可能只授权了更小的回看窗口
     * （例如请求 lookbackMinutes=30）。模型按说明传 60 会被工具校验拒绝，随后反复重试直到
     * 耗尽迭代预算。这里统一按本次上下文的上限截断，而不是把错误抛给模型。
     */
    private static Map<String, Object> clampLookback(Map<String, Object> arguments,
                                                     ToolExecutionContext context) {
        if (arguments == null || !arguments.containsKey("lookbackMinutes")) {
            return arguments;
        }
        Object value = arguments.get("lookbackMinutes");
        Integer minutes = null;
        if (value instanceof Number number && number.doubleValue() == number.intValue()) {
            minutes = number.intValue();
        } else if (value instanceof String text) {
            try {
                minutes = Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return arguments;
            }
        }
        if (minutes == null) {
            return arguments;
        }
        int max = Math.max(1, context.maxLookbackMinutes());
        int clamped = Math.max(1, Math.min(minutes, max));
        if (clamped == minutes) {
            return arguments;
        }
        Map<String, Object> copy = new java.util.LinkedHashMap<>(arguments);
        copy.put("lookbackMinutes", clamped);
        return copy;
    }

    private void failStep(StepRef step, Throwable error) {
        if (step != null) {
            persistenceService.failStep(step, error.getClass().getSimpleName(), "Tool execution failed");
        }
    }
}
