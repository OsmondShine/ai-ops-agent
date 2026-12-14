package com.example.aiops.tool;

import com.example.aiops.context.ToolExecutionContext;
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
import org.springframework.stereotype.Service;

@Service
public class ToolExecutor {

    private static final Logger log = LoggerFactory.getLogger(ToolExecutor.class);

    private final ToolRegistry registry;
    private final ExecutorService toolExecutor;

    public ToolExecutor(ToolRegistry registry, ExecutorService toolExecutor) {
        this.registry = registry;
        this.toolExecutor = toolExecutor;
    }

    public Map<String, Object> execute(String toolName,
                                       Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        AgentTool tool = registry.getRequired(toolName);
        ToolDescriptor descriptor = tool.descriptor();

        if (descriptor.riskLevel() != ToolRiskLevel.READ_ONLY) {
            log.error("Blocked non read-only tool: name={}, taskId={}, risk={}",
                    toolName, context.taskId(), descriptor.riskLevel());
            throw new SecurityException("This runtime only allows READ_ONLY tools: " + toolName);
        }

        if (!context.permissions().containsAll(descriptor.requiredPermissions())) {
            log.warn("Permission denied: name={}, taskId={}, tenant={}, required={}, granted={}",
                    toolName, context.taskId(), context.tenantId(),
                    descriptor.requiredPermissions(), context.permissions());
            throw new SecurityException("Permission denied for tool: " + toolName);
        }

        log.info("Tool start: name={}, taskId={}, tenant={}, user={}, env={}, args={}",
                toolName, context.taskId(), context.tenantId(), context.userId(),
                context.environment(), arguments);
        log.debug("Tool descriptor: name={}, timeoutMs={}, requiredPermissions={}",
                toolName, descriptor.timeout().toMillis(), descriptor.requiredPermissions());

        Instant startedAt = Instant.now();
        // 工具跑在独立线程池里，MDC 是 ThreadLocal，必须显式带过去，
        // 否则工具内部日志会丢失 taskId，事后无法按任务串起来。
        Map<String, String> mdc = OpsLogContext.snapshot();

        Future<Map<String, Object>> future;
        try {
            future = toolExecutor.submit(() -> {
                OpsLogContext.restore(mdc);
                try {
                    return tool.execute(arguments, context);
                } finally {
                    OpsLogContext.clear();
                }
            });
        } catch (RejectedExecutionException ex) {
            log.error("Tool rejected, executor saturated: name={}, taskId={}", toolName, context.taskId());
            throw new ToolExecutionException(toolName, "Tool executor is saturated", ex);
        }

        try {
            Map<String, Object> result = future.get(descriptor.timeout().toMillis(),
                    java.util.concurrent.TimeUnit.MILLISECONDS);
            log.info("Tool success: name={}, taskId={}, tenant={}, elapsedMs={}, resultKeys={}",
                    toolName, context.taskId(), context.tenantId(),
                    Duration.between(startedAt, Instant.now()).toMillis(),
                    result == null ? 0 : result.size());
            return result;
        } catch (TimeoutException ex) {
            future.cancel(true);
            log.warn("Tool timeout: name={}, taskId={}, tenant={}, timeoutMs={}",
                    toolName, context.taskId(), context.tenantId(), descriptor.timeout().toMillis());
            throw new ToolExecutionException(toolName, "Tool timed out", ex);
        } catch (InterruptedException ex) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            log.warn("Tool interrupted: name={}, taskId={}, tenant={}",
                    toolName, context.taskId(), context.tenantId());
            throw new ToolExecutionException(toolName, "Tool execution interrupted", ex);
        } catch (ExecutionException ex) {
            Throwable cause = ex.getCause() == null ? ex : ex.getCause();
            log.warn("Tool failed: name={}, taskId={}, tenant={}, elapsedMs={}, reason={}",
                    toolName, context.taskId(), context.tenantId(),
                    Duration.between(startedAt, Instant.now()).toMillis(), cause.toString());
            log.debug("Tool failure detail: name={}, taskId={}", toolName, context.taskId(), cause);
            throw new ToolExecutionException(toolName, "Tool execution failed", cause);
        }
    }
}
