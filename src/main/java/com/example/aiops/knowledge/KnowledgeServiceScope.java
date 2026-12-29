package com.example.aiops.knowledge;
import java.util.List;
import java.util.Map;
/** Keeps MySQL candidate selection and Elasticsearch service filters aligned. */
final class KnowledgeServiceScope {
    private KnowledgeServiceScope() {}
    static String sqlPredicate(boolean includeGlobal) {
        return includeGlobal
                ? "(v.service_name = ? OR v.service_name IS NULL OR v.service_name = '')"
                : "v.service_name = ?";
    }
    static Map<String,Object> elasticsearchFilter(String serviceName, boolean includeGlobal) {
        if (!includeGlobal) return Map.of("term", Map.of("service_name", serviceName));
        return Map.of("bool", Map.of("should", List.of(
                Map.of("term", Map.of("service_name", serviceName)),
                Map.of("term", Map.of("service_name", ""))),
                "minimum_should_match", 1));
    }
    static boolean matches(String documentService, String requestedService, boolean includeGlobal) {
        if (requestedService == null || requestedService.isBlank()) return false;
        if (requestedService.equals(documentService)) return true;
        return includeGlobal && (documentService == null || documentService.isBlank());
    }
}
