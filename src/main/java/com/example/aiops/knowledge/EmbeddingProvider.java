package com.example.aiops.knowledge;

import java.util.List;

/** Provider-neutral contract; ingestion and query embedding must use the same configured provider. */
public interface EmbeddingProvider {
    List<List<Double>> embedAll(List<String> texts);
    String providerName();
    String modelName();
    int dimensions();
}
