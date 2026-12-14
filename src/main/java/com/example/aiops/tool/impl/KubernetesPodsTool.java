package com.example.aiops.tool.impl;

import com.example.aiops.config.properties.KubernetesProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.ToolArguments;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import com.example.aiops.util.MapUtils;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

//@Component
public class KubernetesPodsTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(KubernetesPodsTool.class);

    private static final ParameterizedTypeReference<Map<String, Object>> MAP_TYPE =
            new ParameterizedTypeReference<>() { };
    private static final Pattern SAFE_SELECTOR = Pattern.compile("[A-Za-z0-9_.-]+=[A-Za-z0-9_.-]+(,[A-Za-z0-9_.-]+=[A-Za-z0-9_.-]+)*");

    private final RestClient restClient;
    private final KubernetesProperties properties;

    public KubernetesPodsTool(@Qualifier("kubernetesRestClient") RestClient kubernetesRestClient,
                              KubernetesProperties properties) {
        this.restClient = kubernetesRestClient;
        this.properties = properties;
    }

    @Override
    public ToolDescriptor descriptor() {
        return new ToolDescriptor(
                "get_k8s_pod_status",
                "Read-only query of Kubernetes Pods and recent namespace Events. Never changes cluster state.",
                ToolRiskLevel.READ_ONLY,
                Set.of("OPS_K8S_READ"),
                Duration.ofSeconds(20)
        );
    }

    @Override
    public Map<String, Object> execute(Map<String, Object> arguments,
                                       ToolExecutionContext context) {
        String namespace = ToolArguments.requiredName(arguments, "namespace");
        if (!context.allowedNamespaces().contains(namespace)
                || !properties.allowedNamespaceSet().contains(namespace)) {
            log.warn("Kubernetes namespace denied: namespace={}, taskId={}, allowed={}",
                    namespace, context.taskId(), context.allowedNamespaces());
            throw new SecurityException("Namespace is not allowed: " + namespace);
        }

        String labelSelector = ToolArguments.optionalText(arguments, "labelSelector", "");
        if (!labelSelector.isBlank() && !SAFE_SELECTOR.matcher(labelSelector).matches()) {
            log.warn("Invalid labelSelector rejected: selector={}, taskId={}", labelSelector, context.taskId());
            throw new IllegalArgumentException("Invalid labelSelector format");
        }

        log.debug("Kubernetes query start: namespace={}, taskId={}, labelSelector='{}'",
                namespace, context.taskId(), labelSelector);

        String token = resolveBearerToken();
        Map<String, Object> podResponse = restClient.get()
                .uri(uriBuilder -> {
                    var builder = uriBuilder.path("/api/v1/namespaces/{namespace}/pods")
                            .queryParam("limit", 100);
                    if (!labelSelector.isBlank()) builder.queryParam("labelSelector", labelSelector);
                    return builder.build(namespace);
                })
                .headers(headers -> setBearer(headers, token))
                .retrieve()
                .body(MAP_TYPE);

        Map<String, Object> eventResponse = restClient.get()
                .uri(uriBuilder -> uriBuilder.path("/api/v1/namespaces/{namespace}/events")
                        .queryParam("limit", 50).build(namespace))
                .headers(headers -> setBearer(headers, token))
                .retrieve()
                .body(MAP_TYPE);

        List<Map<String, Object>> pods = summarizePods(MapUtils.asList(
                MapUtils.asMap(podResponse).get("items")));
        List<Map<String, Object>> events = summarizeEvents(MapUtils.asList(
                MapUtils.asMap(eventResponse).get("items")));

        // 非 Running 的 Pod 是诊断的核心线索，单独点名，避免被日志量淹没
        List<String> abnormal = pods.stream()
                .filter(pod -> !"Running".equals(String.valueOf(pod.get("phase"))) || hasUnreadyContainer(pod))
                .map(pod -> pod.get("name") + ":" + pod.get("phase"))
                .toList();

        if (abnormal.isEmpty()) {
            log.info("Kubernetes query done: namespace={}, taskId={}, pods={}, events={}",
                    namespace, context.taskId(), pods.size(), events.size());
        } else {
            log.warn("Kubernetes abnormal pods detected: namespace={}, taskId={}, pods={}, events={}, abnormal={}",
                    namespace, context.taskId(), pods.size(), events.size(), abnormal);
        }

        return Map.of(
                "status", "SUCCESS",
                "source", "kubernetes",
                "tenantId", context.tenantId(),
                "namespace", namespace,
                "podCount", pods.size(),
                "pods", pods,
                "recentEvents", events
        );
    }

    private List<Map<String, Object>> summarizePods(List<Object> items) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : items.stream().limit(30).toList()) {
            Map<String, Object> pod = MapUtils.asMap(item);
            Map<String, Object> metadata = MapUtils.asMap(pod.get("metadata"));
            Map<String, Object> status = MapUtils.asMap(pod.get("status"));
            List<Map<String, Object>> containers = MapUtils.asList(status.get("containerStatuses"))
                    .stream().map(MapUtils::asMap).map(container -> {
                        Map<String, Object> safeContainer = new LinkedHashMap<>();
                        safeContainer.put("name", valueOr(container.get("name"), ""));
                        safeContainer.put("ready", valueOr(container.get("ready"), false));
                        safeContainer.put("restartCount", valueOr(container.get("restartCount"), 0));
                        safeContainer.put("state", valueOr(container.get("state"), Map.of()));
                        return safeContainer;
                    }).toList();
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", metadata.getOrDefault("name", ""));
            entry.put("createdAt", metadata.getOrDefault("creationTimestamp", ""));
            entry.put("phase", status.getOrDefault("phase", "Unknown"));
            entry.put("podIP", status.getOrDefault("podIP", ""));
            entry.put("containerStatuses", containers);
            result.add(entry);
        }
        return result;
    }

    private List<Map<String, Object>> summarizeEvents(List<Object> items) {
        return items.stream()
                .map(MapUtils::asMap)
                .sorted((left, right) -> String.valueOf(
                        MapUtils.asMap(right.get("metadata")).getOrDefault("creationTimestamp", ""))
                        .compareTo(String.valueOf(MapUtils.asMap(left.get("metadata"))
                                .getOrDefault("creationTimestamp", ""))))
                .limit(10)
                .map(event -> {
                    Map<String, Object> involved = MapUtils.asMap(event.get("involvedObject"));
                    Map<String, Object> metadata = MapUtils.asMap(event.get("metadata"));
                    Map<String, Object> safeEvent = new LinkedHashMap<>();
                    safeEvent.put("name", valueOr(metadata.get("name"), ""));
                    safeEvent.put("type", valueOr(event.get("type"), ""));
                    safeEvent.put("reason", valueOr(event.get("reason"), ""));
                    safeEvent.put("object", valueOr(involved.get("name"), ""));
                    safeEvent.put("message", valueOr(event.get("message"), ""));
                    safeEvent.put("count", valueOr(event.get("count"), 1));
                    safeEvent.put("lastTimestamp", valueOr(event.get("lastTimestamp"), ""));
                    return safeEvent;
                }).toList();
    }

    private boolean hasUnreadyContainer(Map<String, Object> pod) {
        return MapUtils.asList(pod.get("containerStatuses")).stream()
                .map(MapUtils::asMap)
                .anyMatch(container -> !Boolean.TRUE.equals(container.get("ready")));
    }

    private Object valueOr(Object value, Object fallback) {
        return value == null ? fallback : value;
    }

    private String resolveBearerToken() {
        if (properties.getBearerToken() != null && !properties.getBearerToken().isBlank()) {
            return properties.getBearerToken().trim();
        }
        String tokenFile = properties.getTokenFile();
        if (tokenFile != null && !tokenFile.isBlank()) {
            try {
                if (Files.isReadable(Path.of(tokenFile))) {
                    return Files.readString(Path.of(tokenFile)).trim();
                }
            } catch (IOException ex) {
                throw new IllegalStateException("Cannot read Kubernetes service-account token", ex);
            }
        }
        throw new IllegalStateException("Kubernetes bearer token is not configured");
    }

    private void setBearer(HttpHeaders headers, String token) {
        headers.setBearerAuth(token);
        headers.set("Accept", "application/json");
    }
}
