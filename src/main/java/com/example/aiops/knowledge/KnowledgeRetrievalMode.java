package com.example.aiops.knowledge;
import java.util.Locale;
public enum KnowledgeRetrievalMode {
    CHUNK, DOCUMENT;
    public static KnowledgeRetrievalMode parse(String value) {
        if (value == null || value.isBlank()) return CHUNK;
        try { return valueOf(value.trim().toUpperCase(Locale.ROOT)); }
        catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("retrievalMode must be CHUNK or DOCUMENT");
        }
    }
}
