package com.example.aiops.tool.impl;

import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.config.properties.PrometheusProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.ToolArguments;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import com.example.aiops.util.MapUtils;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
public class PrometheusMetricsTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(PrometheusMetricsTool.class);

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() { };
    private static final Pattern SAFE_LABEL = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    private final RestClient restClient;
    private final PrometheusProperties properties;
    private final AgentProperties agentProperties;

    public PrometheusMetricsTool(@Qualifier("prometheusRestClient") RestClient prometheusRestClient,
                                 PrometheusProperties properties,
                                 AgentProperties agentProperties) {
        this.restClient = prometheusRestClient;
        this.properties = properties;
        this.agentProperties = agentProperties;
    }

    @Override
    public ToolDescriptor descriptor() {
        return new ToolDescriptor(
                "query_service_metrics",
                "Read-only query of one service's HTTP rate/5xx/p95 plus JVM heap, GC pause and promotion, "
                        + "thread states, Metaspace, Tomcat worker threads and Druid connection pool. "
                        + "Use for latency, GC pressure, thread starvation and connection-pool exhaustion diagnosis.",
                ToolRiskLevel.READ_ONLY,
                java.util.Set.of("OPS_METRICS_READ"),
                Duration.ofSeconds(40)
        );
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        String service = ToolArguments.requiredName(arguments, "serviceName");
        if (!SAFE_LABEL.matcher(properties.getServiceLabel()).matches()) {
            throw new IllegalStateException("Invalid Prometheus service label configuration");
        }
        Instant[] range = ToolArguments.timeRange(arguments,
                Math.min(agentProperties.getMaxLookbackMinutes(), context.maxLookbackMinutes()));
        context.requireService(service);
        String selector = properties.getServiceLabel() + "=\"" + service + "\"";
        if (properties.getTenantLabel() != null && !properties.getTenantLabel().isBlank()) {
            requireSafeLabel(properties.getTenantLabel());
            selector += "," + properties.getTenantLabel() + "=\"" + escapeLabelValue(context.tenantId()) + "\"";
        }
        if (properties.getEnvironmentLabel() != null && !properties.getEnvironmentLabel().isBlank()) {
            requireSafeLabel(properties.getEnvironmentLabel());
            selector += "," + properties.getEnvironmentLabel() + "=\"" + escapeLabelValue(context.environment()) + "\"";
        }

        Map<String, String> queries = new LinkedHashMap<>();
        log.debug("Prometheus selector resolved: service={}, taskId={}, selector={}",
                service, context.taskId(), selector);
        queries.put("requestRate", "sum(rate(" + properties.getRequestCountMetric() + "{" + selector + "}[5m]))");
        queries.put("fiveXXRate", "sum(rate(" + properties.getRequestCountMetric() + "{" + selector + ",status=~\"5..\"}[5m]))");
        queries.put("p95LatencySeconds", "histogram_quantile(0.95, sum by (le) (rate(" + properties.getRequestBucketMetric() + "{" + selector + "}[5m])))");
        queries.put("jvmHeapUsedBytes", "sum(" + properties.getHeapUsedMetric() + "{" + selector + ",area=\"heap\"})");

        // ===== 以下为 JVM / 容器层诊断补充 =====
        // 原实现只有 4 条查询，AI 无法回答"是不是 GC 拖慢的""有没有线程卡死"
        // "连接池是否打满"这类问题，只能看到请求量和堆占用两个宏观数字。

        // 堆上限。用 max 而不是 sum：G1 的 Eden/Survivor 的 max 恒为 -1，
        // 求和会把 -2 混进去；G1 Old Gen 的 max 才等于 -Xmx。
        queries.put("jvmHeapMaxBytes",
                "max(" + properties.getHeapMaxMetric() + "{" + selector + ",area=\"heap\"})");
        // GC 时间占比：每秒里有多少秒花在 GC 上。> 0.05 就该怀疑 GC 压力，
        // > 0.2 基本可以确定是 GC 导致的响应变慢。
        queries.put("jvmGcPauseRate",
                "sum(rate(" + properties.getGcPauseSumMetric() + "{" + selector + "}[5m]))");
        // 单次最大停顿。平均值会掩盖长尾，排查"偶发卡顿"必须看 max。
        queries.put("jvmGcMaxPauseSeconds",
                "max(" + properties.getGcPauseMaxMetric() + "{" + selector + "})");
        // 晋升速率：年轻代对象晋升到老年代的字节数/秒。持续偏高说明对象生命周期长，
        // 是"老年代缓慢增长但没 OOM"的典型信号。
        queries.put("jvmGcPromotedBytesPerSec",
                "sum(rate(" + properties.getGcPromotedMetric() + "{" + selector + "}[5m]))");
        queries.put("jvmThreadsLive",
                "sum(" + properties.getThreadsLiveMetric() + "{" + selector + "})");
        // 阻塞线程数。持续 > 0 说明有锁竞争，是"CPU 不高但接口慢"的常见原因。
        queries.put("jvmThreadsBlocked",
                "sum(" + properties.getThreadsStatesMetric() + "{" + selector + ",state=\"blocked\"})");
        // Metaspace。注意 id 标签是 "Metaspace" 首字母大写，
        // 写成 id="metaspace" 会返回空序列，然后被误判成"没有 Metaspace"。
        queries.put("jvmMetaspaceUsedBytes",
                "sum(" + properties.getHeapUsedMetric() + "{" + selector + ",area=\"nonheap\",id=\"Metaspace\"})");
        // Tomcat 工作线程。逼近 max 时新请求开始排队，表现为吞吐上不去。
        queries.put("tomcatThreadsBusy",
                "sum(" + properties.getTomcatBusyMetric() + "{" + selector + "})");
        // Druid 连接池。active 逼近 max 或 waiting > 0 时，
        // 接口会变慢但 CPU/内存都正常，最容易被误判成网络问题。
        queries.put("druidConnectionsActive",
                "sum(" + properties.getDruidActiveMetric() + "{" + selector + "})");
        queries.put("druidConnectionsWaiting",
                "sum(" + properties.getDruidWaitingMetric() + "{" + selector + "})");

        Map<String, Object> metrics = new LinkedHashMap<>();
        Instant startedAt = Instant.now();
        for (Map.Entry<String, String> entry : queries.entrySet()) {
            metrics.put(entry.getKey(), queryRange(entry.getValue(), range[0], range[1]));
        }

        // 空序列是诊断里最常见的数据缺口，必须显式记下来，否则模型会把"查不到"当成"正常"
        String seriesCounts = metrics.entrySet().stream()
                .map(entry -> entry.getKey() + "=" + MapUtils.asList(
                        MapUtils.asMap(entry.getValue()).get("series")).size())
                .collect(Collectors.joining(","));
        long totalSeries = metrics.values().stream()
                .mapToLong(value -> MapUtils.asList(MapUtils.asMap(value).get("series")).size())
                .sum();

        if (totalSeries == 0) {
            log.warn("Prometheus returned no series at all: service={}, taskId={}, selector={}, range=[{},{}], detail={}",
                    service, context.taskId(), selector, range[0], range[1], seriesCounts);
        } else {
            log.info("Prometheus query done: service={}, taskId={}, elapsedMs={}, series={}",
                    service, context.taskId(),
                    java.time.Duration.between(startedAt, Instant.now()).toMillis(), seriesCounts);
        }

        return Map.of(
                "status", "SUCCESS",
                "source", "prometheus",
                "serviceName", service,
                "tenantId", context.tenantId(),
                "environment", context.environment(),
                "startTime", range[0].toString(),
                "endTime", range[1].toString(),
                "metrics", metrics,
                "note", "Metric names and service labels must match the target Prometheus instrumentation."
        );
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private void requireSafeLabel(String label) {
        if (!SAFE_LABEL.matcher(label).matches()) {
            throw new IllegalStateException("Invalid Prometheus label configuration");
        }
    }

    private String escapeLabelValue(String value) {
        if (value == null || !value.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new IllegalArgumentException("Tenant or environment label value is invalid");
        }
        return value;
    }

    private Map<String, Object> queryRange(String promQl, Instant start, Instant end) {
        // PromQL 里的 {} 会被 Spring 的 URI 模板引擎当成变量占位符，
        // 必须自己编码后以完整 URI 传入，否则抛 "Not enough variable values available to expand"。
        String uri = "/api/v1/query_range?query=" + encode(promQl)
                + "&start=" + encode(start.toString())
                + "&end=" + encode(end.toString())
                + "&step=60s";
        Map<String, Object> response = restClient.get()
                .uri(URI.create(uri))
                .retrieve()
                .onStatus(HttpStatusCode::isError, (request, result) -> {
                    log.warn("Prometheus HTTP error: status={}, promQl={}", result.getStatusCode(), promQl);
                    throw new IllegalStateException("Prometheus HTTP error: " + result.getStatusCode());
                })
                .body(MAP_TYPE);

        if (response == null || !"success".equals(response.get("status"))) {
            log.warn("Prometheus query did not return success: status={}, promQl={}",
                    response == null ? "null" : response.get("status"), promQl);
            throw new IllegalStateException("Prometheus query did not return success");
        }
        Map<String, Object> data = MapUtils.asMap(response.get("data"));
        List<Object> result = MapUtils.asList(data.get("result"));
        return Map.of(
                "resultType", data.getOrDefault("resultType", "unknown"),
                "series", result.stream().limit(10).toList()
        );
    }
}
