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

@Component
public class ElasticsearchLogsTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(ElasticsearchLogsTool.class);

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() { };

    private final RestClient restClient;
    private final ElasticsearchProperties properties;
    private final AgentProperties agentProperties;

    public ElasticsearchLogsTool(@Qualifier("elasticsearchRestClient") RestClient elasticsearchRestClient,
                                  ElasticsearchProperties properties,
                                  AgentProperties agentProperties) {
        this.restClient = elasticsearchRestClient;
        this.properties = properties;
        this.agentProperties = agentProperties;
    }

    @Override
    public ToolDescriptor descriptor() {
        return new ToolDescriptor(
                "search_service_logs",
                "Read-only search of recent Elasticsearch logs for a service. Returns a small set of matching log records.",
                ToolRiskLevel.READ_ONLY,
                java.util.Set.of("OPS_LOGS_READ"),
                Duration.ofSeconds(12)
        );
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        String service = ToolArguments.requiredName(arguments, "serviceName");
        context.requireService(service);
        String keyword = ToolArguments.optionalText(arguments, "keyword", "");
        String logType = ToolArguments.optionalText(arguments, "logType", "");
        int lookback = ToolArguments.boundedLookback(arguments,
                Math.min(agentProperties.getMaxLookbackMinutes(), context.maxLookbackMinutes()));
        int size = parseSize(arguments.get("size"));
        Instant end = Instant.now();
        Instant start = end.minusSeconds(lookback * 60L);

        List<Object> filters = new ArrayList<>();
        // TODO 踩坑
        // 精确匹配必须打到 keyword 子字段，不能打 text 主字段。
        // service.name 在 ECS/Filebeat 模板里是 text（+ .keyword 子字段），
        // term 查询 text 字段不会分词，ES 里存的是分词后的 token（ticket / order），
        // 拿整串 "ticket-order" 去 term 查询永远 0 命中。
        // 这个坑的可怕之处：filter 静默返回 0，不报错，AI 会把"查不到"
        // 直接写成"没有日志/没有异常"，得出完全相反的结论。
        filters.add(keywordOrPlainTerm(properties.getServiceField(), service));
        // 访问日志（log_type=access）、应用日志（log_type=app）、JVM 控制台日志（log_type=jvm）
        // 在同一个 order-* 索引模式下，但文档结构完全不同：访问日志有 method/uri/status/duration_ms，
        // 应用日志只有 message，JVM 日志是 stdout/stderr（OOM、hs_err）。
        // 混在一起返回时，AI 容易把"应用日志里没有 uri 字段"误判成"没有访问日志"。
        // 所以允许按 log_type 精确筛选。
        if (!logType.isBlank()) {
            filters.add(keywordOrPlainTerm("log_type", logType));
        }
        if (properties.getTenantField() != null && !properties.getTenantField().isBlank()) {
            filters.add(keywordOrPlainTerm(properties.getTenantField(), context.tenantId()));
        }
        if (properties.getEnvironmentField() != null && !properties.getEnvironmentField().isBlank()) {
            filters.add(keywordOrPlainTerm(properties.getEnvironmentField(), context.environment()));
        }
        filters.add(Map.of("range", Map.of(properties.getTimestampField(),
                Map.of("gte", start.toString(), "lte", end.toString()))));

        Map<String, Object> bool = new LinkedHashMap<>();
        bool.put("filter", filters);
        if (!keyword.isBlank()) {
            // 原来只 match message 字段。结构化访问日志（AccessLogFilter 输出的 JSON）
            // 根本没有 message 字段，keyword 查询必然 0 命中，
            // AI 会误判成"没有日志"，但其实是查法不匹配字段结构。
            // 改成 simple_query_string 跨业务字段检索，且不会因 / ? : 等字符抛语法错误。
            bool.put("must", List.of(Map.of("simple_query_string", Map.of(
                    "query", keyword,
                    "fields", List.of(
                            properties.getMessageField(),
                            "uri", "method", "status", "traceId", "errorClass",
                            "userAgent", "query", "thread"),
                    "default_operator", "OR",
                    "lenient", true
            ))));
        } else {
            // 无关键词时的"异常优先"：在 query 阶段就把异常行顶上来，而不是取回来再排。
            //
            // 为什么必须在 ES 端做：本地重排要先取候选集，但日志量大时
            // 最近 N 条全是 INFO/DEBUG 噪声（Druid 的 PS-userId 一行一个连接池内部输出），
            // 真正的 OOM 可能已经在一两百条之外，根本进不了候选集。
            // 实测：取最近 60 条全在 OOM 之后，重排再准也捞不到它。
            //
            // 用 should + boost 打分：OOM/hs_err 权重最高，其次是线程级异常头、
            // FATAL、ERROR、Caused by。minimum_should_match=0 保证普通日志照常返回，
            // 只是排在后面。AI 一次调用就能看到异常，不必靠猜关键词消耗调用次数。
            List<Object> boosts = new ArrayList<>();
            boosts.add(boostClause(properties.getMessageField(), "OutOfMemoryError", 50));
            boosts.add(boostClause(properties.getMessageField(), "hs_err", 50));
            boosts.add(boostClause(properties.getMessageField(), "StackOverflowError", 45));
            boosts.add(boostClause(properties.getMessageField(), "Exception in thread", 40));
            boosts.add(boostClause(properties.getMessageField(), "FATAL", 30));
            boosts.add(boostClause(properties.getMessageField(), "ERROR", 20));
            boosts.add(boostClause(properties.getMessageField(), "Caused by", 15));
            bool.put("should", boosts);
            bool.put("minimum_should_match", 0);
        }

        // 有关键词时按时间倒序（AI 已经知道要找什么，最新优先）；
        // 无关键词时按 _score 优先（异常行在前），同分再按时间倒序。
        Object sortClause = keyword.isBlank()
                ? List.of("_score", Map.of(properties.getTimestampField(), Map.of("order", "desc")))
                : List.of(Map.of(properties.getTimestampField(), Map.of("order", "desc")));

        Map<String, Object> body = Map.of(
                "size", size,
                "track_total_hits", false,
                "sort", sortClause,
                // 不再用白名单列举字段：白名单写死了 message/trace.id 这套纯文本日志的字段，
                // 结构化日志的 status / duration_ms / uri 全被过滤掉，
                // AI 拿到文档也看不到状态码和耗时。
                // 改为排除 Filebeat 注入的元数据，业务字段全部保留。
                "_source", Map.of("excludes", List.of(
                        "agent", "host", "ecs", "input", "log", "event", "tags", "fields", "container")),
                "query", Map.of("bool", bool)
        );

        Map<String, Object> response = restClient.post()
                .uri("/{index}/_search", properties.getIndexPattern())
                .contentType(MediaType.APPLICATION_JSON)
                .headers(this::applyAuthentication)
                .body(body)
                .retrieve()
                .body(MAP_TYPE);

        Map<String, Object> hits = MapUtils.asMap(response == null ? null : response.get("hits"));
        List<Object> rawHits = MapUtils.asList(hits.get("hits"));
        List<Map<String, Object>> safeHits = rawHits.stream()
                .limit(size)
                .map(MapUtils::asMap)
                .map(this::toSafeHit)
                .toList();

        if (safeHits.isEmpty()) {
            log.warn("Elasticsearch returned no logs: service={}, taskId={}, index={}, keyword='{}', range=[{},{}]",
                    service, context.taskId(), properties.getIndexPattern(), keyword, start, end);
        } else {
            log.info("Elasticsearch query done: service={}, taskId={}, index={}, keyword='{}', returned={}",
                    service, context.taskId(), properties.getIndexPattern(), keyword, safeHits.size());
            log.debug("Elasticsearch hit sample: service={}, taskId={}, firstHit={}",
                    service, context.taskId(), safeHits.get(0));
        }

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("status", "SUCCESS");
        result.put("source", "elasticsearch");
        result.put("serviceName", service);
        result.put("tenantId", context.tenantId());
        result.put("environment", context.environment());
        result.put("startTime", start.toString());
        result.put("endTime", end.toString());
        result.put("returned", safeHits.size());
        // 没指定 logType 时，返回结果里混着三种结构完全不同的日志。
        // 不给提示的话，AI 会拿这几条去回答"哪个接口慢"这类问题，
        // 而实际上访问日志可能只占两三条，结论是错的。
        if (safeHits.isEmpty()) {
            // 空结果是正常查询结果，不是工具失败。明确告诉模型不要反复重试，
            // 否则模型会换着 logType/keyword 连查好几次，把迭代与 token 预算耗光后 500。
            result.put("hint", "该时间范围内没有任何匹配日志（查询本身成功，不是工具故障）。"
                    + "不要用相同或相近参数重复调用 search_service_logs；"
                    + "请基于已获取的监控指标给出结论，并明确说明该时间窗口内无日志。");
        } else if (logType.isBlank()) {
            result.put("hint", "本次未指定 logType，结果混合了 access/app/jvm 三种日志。"
                    + "如果要分析接口的请求量、状态码分布、响应耗时，请重新调用并指定 logType=access；"
                    + "分析进程崩溃/OOM 请指定 logType=jvm；分析业务异常请指定 logType=app。");
        }
        result.put("hits", safeHits);
        return result;
    }

    /**
     * 把字段名映射到适合 term 精确匹配的写法。
     *
     * <p>问题：Elasticsearch 里同一字段在不同索引可能是 text（带 .keyword 子字段）
     * 也可能是 keyword。term 查询 text 主字段不会分词，拿整串去比对必然 0 命中，
     * 而且不报错——这种静默失败会让 AI 把"查不到"写成"没异常"。
     *
     * <p>做法：优先 .keyword 子字段；但如果某些索引该字段本身就是 keyword，
     * 加 .keyword 反而查不到。所以不能二选一，交给调用方用 should 兜底。
     * 这里只返回主写法（.keyword 优先），需要容错时用 {@link #keywordOrPlainTerm}。
     */
    private String keywordSubField(String field) {
        if (field == null || field.isBlank()) {
            return field;
        }
        // 已经是 .keyword 或本来就是 keyword 字段，不重复追加
        if (field.endsWith(".keyword")) {
            return field;
        }
        return field + ".keyword";
    }

    /**
     * 生成"精确匹配该字段"的查询子句，同时兼容 text+keyword 与纯 keyword 两种映射。
     *
     * <p>返回 bool.should：命中任意一个即可。minimum_should_match=1 保证必须有命中，
     * 不会因为 should 语义退化成"可选条件"而放大结果集。
     */
    private Map<String, Object> keywordOrPlainTerm(String field, String value) {
        List<Object> should = new ArrayList<>();
        String sub = keywordSubField(field);
        if (!sub.equals(field)) {
            should.add(Map.of("term", Map.of(sub, value)));
        }
        should.add(Map.of("term", Map.of(field, value)));
        return Map.of("bool", Map.of(
                "should", should,
                "minimum_should_match", 1
        ));
    }

    /**
     * 构造一个"命中即加分"的子句。
     *
     * <p>用 match_phrase 而不是 match：异常特征串（OutOfMemoryError、Caused by）
     * 必须整体出现才算数，拆词后 match 会把只含 "memory" 的普通日志也算进来。
     */
    private Map<String, Object> boostClause(String field, String phrase, float boost) {
        return Map.of("match_phrase", Map.of(field, Map.of("query", phrase, "boost", boost)));
    }

    private int parseSize(Object value) {        if (value == null) return 10;
        try {
            int size = Integer.parseInt(value.toString());
            if (size < 1 || size > 20) throw new IllegalArgumentException("size must be between 1 and 20");
            return size;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("size must be an integer", ex);
        }
    }

    private Map<String, Object> toSafeHit(Map<String, Object> hit) {
        Map<String, Object> source = MapUtils.asMap(hit.get("_source"));
        Map<String, Object> safeSource = new LinkedHashMap<>();
        source.forEach((key, value) -> {
            String lower = key.toLowerCase();
            if (lower.contains("password") || lower.contains("token")
                    || lower.contains("secret") || lower.contains("authorization")
                    || lower.contains("api_key")) {
                safeSource.put(key, "[REDACTED]");
            } else if (value instanceof String text) {
                safeSource.put(key, redactAndLimit(text));
            } else {
                safeSource.put(key, value);
            }
        });
        return Map.of(
                "id", String.valueOf(hit.getOrDefault("_id", "")),
                "index", String.valueOf(hit.getOrDefault("_index", "")),
                "source", safeSource
        );
    }

    private String redactAndLimit(String text) {
        String redacted = text.replaceAll(
                "(?i)(password|token|secret|api[_-]?key|authorization)\\s*[=:]\\s*[^,\\s]+",
                "$1=[REDACTED]");
        return redacted.length() > 2000 ? redacted.substring(0, 2000) + "…[TRUNCATED]" : redacted;
    }

    private void applyAuthentication(HttpHeaders headers) {
        if (properties.getApiKey() != null && !properties.getApiKey().isBlank()) {
            headers.set("Authorization", "ApiKey " + properties.getApiKey());
        } else if (properties.getUsername() != null && !properties.getUsername().isBlank()) {
            headers.setBasicAuth(properties.getUsername(), properties.getPassword());
        }
    }
}
