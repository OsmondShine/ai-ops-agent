package com.example.aiops.knowledge;

import java.util.List;
import org.springframework.stereotype.Component;

/** Application facade shared by document ingestion and semantic query search. */
@Component
public class KnowledgeEmbeddingClient {
    private final EmbeddingProvider provider;

    public KnowledgeEmbeddingClient(EmbeddingProvider provider) {
        this.provider = provider;
    }

    public List<Double> embed(String text) {
        return embedAll(List.of(text)).get(0);
    }

    public List<List<Double>> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty() || texts.stream().anyMatch(value -> value == null || value.isBlank())) {
            throw new IllegalArgumentException("Embedding input must contain non-blank text");
        }
        return provider.embedAll(texts);
    }

    public String providerName() { return provider.providerName(); }
    public String modelName() { return provider.modelName(); }
    public int dimensions() { return provider.dimensions(); }
}
