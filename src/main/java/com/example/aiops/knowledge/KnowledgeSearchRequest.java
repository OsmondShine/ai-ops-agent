package com.example.aiops.knowledge;

public record KnowledgeSearchRequest(
        String query,
        String serviceName,
        Integer topK,
        Boolean includeGlobal,
        String retrievalMode) {
}
