package com.example.aiops.knowledge;
public record KnowledgeSearchHit(String chunkId, String documentId, int documentVersion, String title,
        String sourceUri, String sectionPath, String content, double score) {}
