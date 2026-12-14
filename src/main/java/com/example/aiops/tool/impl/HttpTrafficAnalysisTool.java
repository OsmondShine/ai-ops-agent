package com.example.aiops.tool.impl;

import com.example.aiops.config.properties.AgentProperties;
import com.example.aiops.config.properties.ElasticsearchProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.ToolArguments;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import com.example.aiops.util.MapUtils;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/**
 * 按接口维度聚合访问日志，回答"哪个接口错误多、哪个慢"。
 *
 * <p>为什么需要这个工具，而不是让 AI 用 search_service_logs 自己数：
 * search_service_logs 最多返回 20 条原始日志，AI 从 20 条里数不出
 * "126 次调用、116 次错误、p95 4914ms、状态码 411×108 / 200×10 / 502×8"
 * 这种统计结论。它要么给不出数字，要么基于抽样瞎猜，而且为了凑样本
 * 会反复调用工具，几次就把单轮调用预算耗光，最后连结论都输出不了。
 *
 * <p>这里直接用 Elasticsearch 的 terms 聚合 + percentiles 一次算完，
 * 一次调用给出完整画像，AI 只负责解读。
 */
@Component
public class HttpTrafficAnalysisTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(HttpTrafficAnalysisTool.class);

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() { };

    private final RestClient restClient;
    private final ElasticsearchProperties properties;
    private final AgentProperties agentProperties;

    public HttpTrafficAnalysisTool(
            @Qualifier("elasticsearchRestClient") RestClient elasticsearchRestClient,
            ElasticsearchProperties properties,
            AgentProperties agentProperties) {
        this.restClient = elasticsearchRestClient;
        this.properties = properties;
        this.agentProperties = agentProperties;
    }

    @Override
    public ToolDescriptor descriptor() {
        return new ToolDescriptor(
                "analyze_http_traffic",
                "按接口聚合 HTTP 访问日志：调用次数、错误数、错误率、平均/最大耗时、p95/p99、状态码分布。只读。",
                ToolRiskLevel.READ_ONLY,
                java.util.Set.of("OPS_LOGS_READ"),
                Duration.ofSeconds(15)
        );
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> arguments, ToolExecutionContext context) {
        String service = ToolArguments.requiredName(arguments, "serviceName");
        context.requireService(service);
        int lookback = ToolArguments.boundedLookback(arguments,
                Math.min(agentProperties.getMaxLookbackMinutes(), context.maxLookbackMinutes()));
        int topN = parseTopN(arguments.get("topN"));

        Instant end = Instant.now();
        Instant start = end.minusSeconds(lookback * 60L);

        List<Object> filters = new ArrayList<>();
        filters.add(keywordOrPlainTerm(properties.getServiceField(), service));
        filters.add(keywordOrPlainTerm("log_type", "access"));
        if (properties.getTenantField() != null && !properties.getTenantField().isBlank()) {
            filters.add(keywordOrPlainTerm(properties.getTenantField(), context.tenantId()));
        }
        if (properties.getEnvironmentField() != null && !properties.getEnvironmentField().isBlank()) {
            filters.add(keywordOrPlainTerm(properties.getEnvironmentField(), context.environment()));
        }
        filters.add(Map.of("range", Map.of(properties.getTimestampField(),
                Map.of("gte", start.toString(), "lte", end.toString()))));

        // 聚合维度：uri
        // - err：status >= 400 的子聚合，直接算错误数，避免 AI 自己减
        // - pct：p95/p99，比 avg 更能反映"慢"（少数慢请求会把 avg 拉平，p95 不会）
        // - codes：状态码分布，能区分 4xx（客户端问题）和 5xx（服务端问题）
        Map<String, Object> aggs = Map.of(
                "by_uri", Map.of(
                        "terms", Map.of("field", "uri.keyword", "size", topN, "order", Map.of("_count", "desc")),
                        "aggs", Map.of(
                                "err", Map.of("filter", Map.of("range", Map.of("status", Map.of("gte", 400)))),
                                "srv_err", Map.of("filter", Map.of("range", Map.of("status", Map.of("gte", 500)))),
                                "pct", Map.of("percentiles", Map.of(
                                        "field", "duration_ms", "percents", List.of(50, 95, 99))),
                                "avg_dur", Map.of("avg", Map.of("field", "duration_ms")),
                                "max_dur", Map.of("max", Map.of("field", "duration_ms")),
                                "codes", Map.of("terms", Map.of("field", "status", "size", 8))
                        )
                )
        );

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("size", 0);
        body.put("track_total_hits", true);
        body.put("query", Map.of("bool", Map.of("filter", filters)));
        body.put("aggs", aggs);

        Map<String, Object> response = restClient.post()
                .uri("/{index}/_search", properties.getIndexPattern())
                .contentType(MediaType.APPLICATION_JSON)
                .headers(this::applyAuthentication)
                .body(body)
                .retrieve()
                .body(MAP_TYPE);

        Map<String, Object> hits = MapUtils.asMap(response == null ? null : response.get("hits"));
        long total = extractTotal(hits);

        Map<String, Object> aggRoot = MapUtils.asMap(response == null ? null : response.get("aggregations"));
        Map<String, Object> byUri = MapUtils.asMap(aggRoot.get("by_uri"));
        List<Object> buckets = MapUtils.asList(byUri.get("buckets"));

        List<Map<String, Object>> endpoints = new ArrayList<>();
        long totalErrors = 0;
        long totalServerErrors = 0;
        for (Object raw : buckets) {
            Map<String, Object> bucket = MapUtils.asMap(raw);
            long calls = toLong(bucket.get("doc_count"));
            long errors = toLong(MapUtils.asMap(bucket.get("err")).get("doc_count"));
            long serverErrors = toLong(MapUtils.asMap(bucket.get("srv_err")).get("doc_count"));
            totalErrors += errors;
            totalServerErrors += serverErrors;

            Map<String, Object> pct = MapUtils.asMap(MapUtils.asMap(bucket.get("pct")).get("values"));
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("uri", bucket.get("key"));
            row.put("calls", calls);
            row.put("errors", errors);
            row.put("serverErrors", serverErrors);
            row.put("errorRate", calls == 0 ? 0.0 : round(errors * 100.0 / calls));
            row.put("avgMs", round(toDouble(MapUtils.asMap(bucket.get("avg_dur")).get("value"))));
            row.put("maxMs", toLong(MapUtils.asMap(bucket.get("max_dur")).get("value")));
            row.put("p50Ms", round(toDouble(pct.get("50.0"))));
            row.put("p95Ms", round(toDouble(pct.get("95.0"))));
            row.put("p99Ms", round(toDouble(pct.get("99.0"))));
            row.put("statusCodes", extractCodes(bucket));
            endpoints.add(row);
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "SUCCESS");
        result.put("source", "elasticsearch");
        result.put("serviceName", service);
        result.put("startTime", start.toString());
        result.put("endTime", end.toString());
        result.put("totalRequests", total);
        result.put("totalErrors", totalErrors);
        result.put("totalServerErrors", totalServerErrors);
        result.put("overallErrorRate", total == 0 ? 0.0 : round(totalErrors * 100.0 / total));
        result.put("endpoints", endpoints);
        result.put("note", "calls/errors/p95Ms 等均为该时间窗口内的真实聚合值，可直接引用。"
                + "serverErrors 只统计 5xx（服务端问题）；errors 含 4xx（可能是参数问题）。"
                + "若某接口 4xx 占绝大多数且 p95 很低，通常是对参数校验拒绝，不是性能问题。"
                // 这个提示不是可选项：该服务的 GlobalExceptionHandler 用
                // response.setStatus(e.getCode()) 把业务码直接当 HTTP 状态码返回，
                // 于是 411 表示"请至少输入一个查询条件"（业务码 OPERATION_FAIL_CODE），
                // 而不是 HTTP 标准的 411 Length Required。不说明的话，
                // AI 会一本正经地分析"客户端缺少 Content-Length 头"，结论完全是错的。
                + "重要：本服务的业务错误码会被 GlobalExceptionHandler 直接写进 HTTP 状态码，"
                + "所以看到 411 不要理解成 HTTP 标准的 Length Required——"
                + "它在本服务里是业务码 OPERATION_FAIL_CODE，含义通常是"
                + "“参数校验失败/缺少查询条件”（例如 /api/order/condition 要求"
                + "订单号、手机号、收货人、买家昵称至少传一个）。"
                + "同理 450 表示参数不可用、401 表示记录已存在。"
                + "判断是否真的是 HTTP 协议错误，要看同时段的 app 日志里有没有对应异常。");

        if (endpoints.isEmpty()) {
            log.warn("HTTP traffic analysis returned no buckets: service={}, taskId={}, range=[{},{}]",
                    service, context.taskId(), start, end);
        } else {
            log.info("HTTP traffic analysis done: service={}, taskId={}, total={}, endpoints={}",
                    service, context.taskId(), total, endpoints.size());
        }
        return result;
    }

    private List<Map<String, Object>> extractCodes(Map<String, Object> bucket) {
        List<Map<String, Object>> codes = new ArrayList<>();
        for (Object raw : MapUtils.asList(MapUtils.asMap(bucket.get("codes")).get("buckets"))) {
            Map<String, Object> b = MapUtils.asMap(raw);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("status", b.get("key"));
            row.put("count", toLong(b.get("doc_count")));
            codes.add(row);
        }
        return codes;
    }

    private long extractTotal(Map<String, Object> hits) {
        Object total = hits.get("total");
        if (total instanceof Map<?, ?> map) {
            Object value = map.get("value");
            return value instanceof Number n ? n.longValue() : 0L;
        }
        return total instanceof Number n ? n.longValue() : 0L;
    }

    private long toLong(Object value) {
        return value instanceof Number n ? n.longValue() : 0L;
    }

    private double toDouble(Object value) {
        return value instanceof Number n ? n.doubleValue() : 0.0;
    }

    private double round(double value) {
        return Math.round(value * 10.0) / 10.0;
    }

    private int parseTopN(Object value) {
        if (value == null) {
            return 10;
        }
        try {
            int n = Integer.parseInt(value.toString());
            if (n < 1 || n > 30) {
                throw new IllegalArgumentException("topN must be between 1 and 30");
            }
            return n;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("topN must be an integer", ex);
        }
    }

    /**
     * 精确匹配同时兼容 text+keyword 与纯 keyword 两种映射。
     *
     * <p>踩过的坑：{@code term} 查 text 主字段不会分词，拿整串 "ticket-order"
     * 去比对必然 0 命中，而且不报错。表现就是"这个服务没有访问日志"，
     * 但实际上是查法不对。所以 must 同时尝试 field.keyword 和 field。
     */
    private Map<String, Object> keywordOrPlainTerm(String field, String value) {
        List<Object> should = new ArrayList<>();
        if (field != null && !field.isBlank() && !field.endsWith(".keyword")) {
            should.add(Map.of("term", Map.of(field + ".keyword", value)));
        }
        should.add(Map.of("term", Map.of(field, value)));
        return Map.of("bool", Map.of("should", should, "minimum_should_match", 1));
    }

    private void applyAuthentication(HttpHeaders headers) {
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            headers.set("Authorization", "ApiKey " + properties.getApiKey());
        }
    }
}
