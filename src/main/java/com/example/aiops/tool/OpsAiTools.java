package com.example.aiops.tool;

import com.example.aiops.context.ToolExecutionContext;
import java.util.Map;
import java.util.Set;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.stereotype.Component;

@Component
public class OpsAiTools {
    private static final Map<String, Set<String>> MODEL_TOOL_ARGUMENTS = Map.of(
            "query_service_metrics", Set.of("serviceName", "lookbackMinutes"),
            "analyze_http_traffic", Set.of("serviceName", "lookbackMinutes", "topN"),
            "search_service_logs", Set.of("serviceName", "keyword", "logType", "lookbackMinutes"),
            "search_operational_knowledge", Set.of("query", "serviceName", "topK", "includeGlobal", "retrievalMode"));

    public Set<String> exposedToolNames() { return MODEL_TOOL_ARGUMENTS.keySet(); }

    public void validateModelArguments(String toolName, Map<String, Object> arguments) {
        Set<String> allowed = MODEL_TOOL_ARGUMENTS.get(toolName);
        if (allowed == null) throw new SecurityException("Tool is not exposed to the model");
        if (!allowed.containsAll(arguments.keySet())) throw new IllegalArgumentException("Unsupported tool argument");
        if ("search_operational_knowledge".equals(toolName)) {
            if (!(arguments.get("query") instanceof String query) || query.isBlank() || query.length() > 2000
                    || !(arguments.get("serviceName") instanceof String service) || service.isBlank()) {
                throw new IllegalArgumentException("Knowledge query and serviceName are required");
            }
            if (arguments.containsKey("topK")) {
                if (!(arguments.get("topK") instanceof Number number)
                        || number.doubleValue() != number.intValue()
                        || number.intValue() < 1 || number.intValue() > 10) {
                    throw new IllegalArgumentException("topK must be an integer from 1 to 10");
                }
            }
            if (arguments.containsKey("includeGlobal") && !(arguments.get("includeGlobal") instanceof Boolean)) {
                throw new IllegalArgumentException("includeGlobal must be boolean");
            }
            if (arguments.containsKey("retrievalMode")) {
                if (!(arguments.get("retrievalMode") instanceof String mode)) {
                    throw new IllegalArgumentException("retrievalMode must be a string");
                }
                com.example.aiops.knowledge.KnowledgeRetrievalMode.parse(mode);
            }
            return;
        }
        if (!arguments.containsKey("serviceName") || !arguments.containsKey("lookbackMinutes")) {
            throw new IllegalArgumentException("Required tool arguments are missing");
        }
        if (!(arguments.get("serviceName") instanceof String)
                || !(arguments.get("lookbackMinutes") instanceof Number)) {
            throw new IllegalArgumentException("Tool argument types are invalid");
        }
        Number lookback = (Number) arguments.get("lookbackMinutes");
        if (lookback.doubleValue() != lookback.intValue()) throw new IllegalArgumentException("lookbackMinutes must be an integer");
        if (arguments.containsKey("topN") && !(arguments.get("topN") instanceof Number)) {
            throw new IllegalArgumentException("topN must be numeric");
        }
        for (String key : Set.of("keyword", "logType")) {
            if (arguments.containsKey(key) && !(arguments.get(key) instanceof String)) {
                throw new IllegalArgumentException(key + " must be a string");
            }
        }
    }

    private final ToolExecutor toolExecutor;

    public OpsAiTools(ToolExecutor toolExecutor) {
        this.toolExecutor = toolExecutor;
    }

    /**
     * 工具参数说明里写的是 1~120，但本次诊断请求可能只授权了更小的回看窗口（如 30 分钟）。
     * 模型按说明传 60 会被下游校验拒绝并反复重试，最终耗尽迭代预算，
     * 因此在这里按本次上下文的上限做截断，而不是把错误抛给模型。
     */
    private static int clampLookback(int requested, ToolContext toolContext) {
        int max = 30;
        Object value = toolContext == null ? null : toolContext.getContext().get("maxLookbackMinutes");
        if (value != null) {
            try {
                max = Integer.parseInt(value.toString());
            } catch (NumberFormatException ignored) {
                // keep default 30
            }
        }
        max = Math.max(1, max);
        return Math.max(1, Math.min(requested, max));
    }

    @Tool(name = "query_service_metrics", description = "查询指定服务最近一段时间的 QPS、5xx 错误速率、P95 延迟和 JVM Heap 使用量。只读工具。")
    public Map<String, Object> queryServiceMetrics(
            @ToolParam(description = "微服务名称，例如 gateway") String serviceName,
            @ToolParam(description = "查询最近多少分钟，1 到 120 之间") int lookbackMinutes,
            ToolContext toolContext) {
        return toolExecutor.execute("query_service_metrics",
                Map.of("serviceName", serviceName, "lookbackMinutes", clampLookback(lookbackMinutes, toolContext)),
                ToolExecutionContext.from(toolContext.getContext()));
    }

    @Tool(name = "analyze_http_traffic",
            description = "按接口维度聚合 HTTP 访问日志，一次返回每个 uri 的调用次数、错误数、错误率、"
                    + "平均/最大耗时、p50/p95/p99 耗时和状态码分布。"
                    + "回答“哪些接口错误率高”“哪个接口慢”“有没有 5xx”“接口 QPS 多少”这类统计问题，"
                    + "必须用这个工具，不要用 search_service_logs 数原始日志——它最多返回 20 条，"
                    + "数不出准确的比例和分位数，而且反复调用会耗尽单轮工具预算。"
                    + "本工具一次调用给出完整画像，结果里的数字可直接引用。只读工具。")
    public Map<String, Object> analyzeHttpTraffic(
            @ToolParam(description = "微服务名称，例如 ticket-order") String serviceName,
            @ToolParam(description = "查询最近多少分钟，1 到 120 之间") int lookbackMinutes,
            @ToolParam(description = "返回调用量最高的前 N 个接口，1 到 30，默认 10", required = false) Integer topN,
            ToolContext toolContext) {
        Map<String, Object> args = new java.util.LinkedHashMap<>();
        args.put("serviceName", serviceName);
        args.put("lookbackMinutes", clampLookback(lookbackMinutes, toolContext));
        args.put("topN", topN == null ? 10 : topN);
        return toolExecutor.execute("analyze_http_traffic", args,
                ToolExecutionContext.from(toolContext.getContext()));
    }

    @Tool(name = "search_service_logs",
            description = "在 Elasticsearch 中查询指定服务的近期日志。三种日志类型，选错类型就查不到东西："
                    + "logType=access 查结构化 HTTP 访问日志（每条含 method/uri/status/duration_ms/traceId/clientIp，"
                    + "回答“有哪些请求、哪些 4xx/5xx、哪个接口慢”必须用这个）；"
                    + "logType=app 查应用运行日志（logback 输出，含业务异常堆栈和 SQL，回答“为什么业务报错”用这个）；"
                    + "logType=jvm 查 JVM 控制台输出（stdout/stderr，含 OutOfMemoryError、hs_err 崩溃、GC 异常、"
                    + "启动失败——回答“进程为什么挂了/内存是否溢出”必须用这个，因为 JVM 致命错误不经过 logback，"
                    + "app 日志里永远找不到）。"
                    + "排障建议：查进程崩溃/OOM 先用 logType=jvm，查业务异常用 logType=app，查接口异常用 logType=access。"
                    + "重要：分析“哪些接口错误多/哪个接口慢”这类问题，必须传 logType=access，"
                    + "因为只有 access 日志有 uri/status/duration_ms 字段；不传 logType 会三种日志混在一起，"
                    + "10 条里可能只有两三条是访问日志，看不出接口维度，等于白查一次。"
                    + "重要：不传 keyword 时结果已按异常严重程度排序（OOM/崩溃 > FATAL > ERROR > 普通日志），"
                    + "所以第一次调用就该不带 keyword 直接看目标 logType，异常通常就在最前面，"
                    + "不要反复换关键词试探——本工具单轮调用次数有上限，猜几次就用完了，最后反而给不出结论。"
                    + "只读工具；最多返回 20 条。")
    public Map<String, Object> searchServiceLogs(
            @ToolParam(description = "微服务名称，例如 gateway") String serviceName,
            @ToolParam(description = "日志关键词；不需要关键词时传空字符串。"
                    + "access 日志匹配 uri/method/status/traceId/userAgent；"
                    + "app 和 jvm 日志匹配 message 正文。"
                    + "关键词按词切分（驼峰会被拆开），所以传 OutOfMemoryError、heap、Exception 都能命中，"
                    + "不要传整句。", required = false) String keyword,
            @ToolParam(description = "日志类型：access=HTTP 访问日志，app=应用运行日志，jvm=JVM 控制台输出"
                    + "（OOM/崩溃/GC）；不筛选传空字符串",
                    required = false) String logType,
            @ToolParam(description = "查询最近多少分钟，1 到 120 之间") int lookbackMinutes,
            ToolContext toolContext) {
        return toolExecutor.execute("search_service_logs",
                Map.of("serviceName", serviceName,
                        "keyword", keyword == null ? "" : keyword,
                        "logType", logType == null ? "" : logType,
                        "lookbackMinutes", clampLookback(lookbackMinutes, toolContext),
                        "size", 10),
                ToolExecutionContext.from(toolContext.getContext()));
    }

    @Tool(name = "search_operational_knowledge",
            description = "检索当前租户和权限范围内的运维手册、SOP、架构文档与历史故障复盘。"
                    + "适用于静态知识；当前指标、日志和集群状态必须调用实时工具。"
                    + "默认只检索目标服务专属知识；只有需要共享知识时才设置 includeGlobal=true。"
                    + "retrievalMode=DOCUMENT 按文档聚合，默认 CHUNK 返回证据片段。"
                    + "结果包含 citationId，最终回答必须只引用检索结果中真实返回的引用，例如 [K1]。")
    public Map<String, Object> searchOperationalKnowledge(
            @ToolParam(description = "要检索的知识问题或故障关键词，最多 2000 字") String query,
            @ToolParam(description = "目标微服务名称，例如 gateway") String serviceName,
            @ToolParam(description = "返回结果数量，1 到 10，默认 5", required = false) Integer topK,
            @ToolParam(description = "是否同时检索 GLOBAL 共享知识，默认 false", required = false) Boolean includeGlobal,
            @ToolParam(description = "检索模式：CHUNK 返回片段；DOCUMENT 按文档聚合，默认 CHUNK", required = false) String retrievalMode,
            ToolContext toolContext) {
        Map<String,Object> arguments = new java.util.LinkedHashMap<>();
        arguments.put("query", query);
        arguments.put("serviceName", serviceName);
        if (topK != null) arguments.put("topK", topK);
        if (includeGlobal != null) arguments.put("includeGlobal", includeGlobal);
        if (retrievalMode != null) arguments.put("retrievalMode", retrievalMode);
        return toolExecutor.execute("search_operational_knowledge", arguments,
                ToolExecutionContext.from(toolContext.getContext()));
    }

//    @Tool(name = "get_k8s_pod_status", description = "查询授权 Kubernetes namespace 中的 Pod 状态、容器重启次数和最近 Events。只读工具。")
    public Map<String, Object> getK8sPodStatus(
            @ToolParam(description = "Kubernetes namespace，必须属于当前用户授权范围") String namespace,
            @ToolParam(description = "可选标签选择器，例如 app=gateway；不筛选时传空字符串", required = false) String labelSelector,
            ToolContext toolContext) {
        return toolExecutor.execute("get_k8s_pod_status",
                Map.of("namespace", namespace,
                        "labelSelector", labelSelector == null ? "" : labelSelector),
                ToolExecutionContext.from(toolContext.getContext()));
    }
}
