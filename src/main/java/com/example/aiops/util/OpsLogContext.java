package com.example.aiops.util;

import com.example.aiops.context.ToolExecutionContext;
import java.util.HashMap;
import java.util.Map;

import org.slf4j.MDC;

/**
 * 把一次诊断请求的上下文塞进 SLF4J MDC，让同一次任务产生的所有日志行
 * （包括工具线程里的日志）都带上同一个 taskId。
 *
 * <p>注意：MDC 基于 ThreadLocal，工具在独立线程池执行，必须显式传递，
 * 见 {@link #snapshot()} 与 {@link #restore(Map)}。
 */
public final class OpsLogContext {

    public static final String TASK_ID = "taskId";
    public static final String TENANT_ID = "tenant";
    public static final String ENVIRONMENT = "env";

    private OpsLogContext() {
    }

    public static void bind(String taskId, String tenantId, String environment) {
        put(TASK_ID, taskId);
        put(TENANT_ID, tenantId);
        put(ENVIRONMENT, environment);
    }

    public static void bind(ToolExecutionContext context) {
        if (context == null) {
            return;
        }
        bind(context.taskId(), context.tenantId(), context.environment());
    }

    public static void clear() {
        MDC.remove(TASK_ID);
        MDC.remove(TENANT_ID);
        MDC.remove(ENVIRONMENT);
    }

    /** 抓取当前线程的 MDC，用于跨线程传递。 */
    public static Map<String, String> snapshot() {
        Map<String, String> current = MDC.getCopyOfContextMap();
        return current == null ? Map.of() : new HashMap<>(current);
    }

    /** 在目标线程恢复 MDC。 */
    public static void restore(Map<String, String> snapshot) {
        if (snapshot == null || snapshot.isEmpty()) {
            return;
        }
        MDC.setContextMap(snapshot);
    }

    private static void put(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        } else {
            MDC.put(key, value);
        }
    }
}
