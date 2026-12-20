package com.example.aiops.knowledge;
import java.util.List;
public record KnowledgeDocumentRequest(String externalKey, String title, String sourceUri, String serviceName,
        String environment, String knowledgeType, String content, List<String> requiredPermissions, List<String> allowedUserIds) {}
