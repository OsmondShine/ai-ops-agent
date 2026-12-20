package com.example.aiops.knowledge;
import com.example.aiops.config.properties.KnowledgeProperties;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
@Component
public class KnowledgeEmbeddingClient {
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE = new ParameterizedTypeReference<>() {};
    private final RestClient client;
    private final KnowledgeProperties properties;
    public KnowledgeEmbeddingClient(@Qualifier("knowledgeEmbeddingRestClient") RestClient client, KnowledgeProperties properties) {
        this.client = client; this.properties = properties;
    }
    public List<Double> embed(String text) {
        return embedAll(List.of(text)).get(0);
    }
    public List<List<Double>> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty() || texts.stream().anyMatch(value -> value == null || value.isBlank()))
            throw new IllegalArgumentException("Embedding input must contain non-blank text");
        if (!properties.isEnabled()) throw new IllegalStateException("Knowledge RAG is disabled");
        List<List<Double>> result = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += 32) {
            List<String> batch = texts.subList(start, Math.min(texts.size(), start + 32));
            Map<String,Object> response = client.post().uri("embeddings").contentType(MediaType.APPLICATION_JSON)
                    .headers(this::applyAuthentication)
                    .body(Map.of("model", properties.getEmbedding().getModel(), "input", batch,
                            "dimensions", properties.getEmbedding().getDimensions()))
                    .retrieve().body(RESPONSE);
            if (response == null || !(response.get("data") instanceof List<?> data) || data.size() != batch.size())
                throw new IllegalStateException("Embedding provider returned an incomplete vector batch");
            List<VectorRow> vectors = new ArrayList<>();
            for (Object item : data) {
                if (!(item instanceof Map<?,?> row) || !(row.get("embedding") instanceof List<?> values)
                        || !(row.get("index") instanceof Number index)) {
                    throw new IllegalStateException("Embedding provider response is malformed");
                }
                if (values.size() != properties.getEmbedding().getDimensions())
                    throw new IllegalStateException("Embedding dimensions do not match configured index dimensions");
                List<Double> vector = values.stream().map(value -> {
                    if (!(value instanceof Number number)) throw new IllegalStateException("Embedding contains a non-numeric value");
                    double v = number.doubleValue();
                    if (!Double.isFinite(v)) throw new IllegalStateException("Embedding contains a non-finite value");
                    return v;
                }).toList();
                vectors.add(new VectorRow(index.intValue(), vector));
            }
            vectors.sort(Comparator.comparingInt(VectorRow::index));
            for (int i = 0; i < vectors.size(); i++) {
                if (vectors.get(i).index() != i) throw new IllegalStateException("Embedding provider returned duplicate or missing indexes");
                result.add(vectors.get(i).vector());
            }
        }
        return List.copyOf(result);
    }
    private void applyAuthentication(HttpHeaders headers) {
        String key = properties.getEmbedding().getApiKey();
        if (key != null && !key.isBlank()) headers.setBearerAuth(key);
    }
    private record VectorRow(int index, List<Double> vector) {}
}
