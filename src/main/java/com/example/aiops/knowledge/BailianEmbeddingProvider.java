package com.example.aiops.knowledge;

import com.example.aiops.config.properties.KnowledgeProperties;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

/** Singapore Alibaba Cloud Model Studio (Bailian) OpenAI-compatible text-embedding-v4 provider. */
@Component
@ConditionalOnProperty(prefix = "ops.knowledge.embedding", name = "provider", havingValue = "bailian", matchIfMissing = true)
public class BailianEmbeddingProvider implements EmbeddingProvider {
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE =
            new ParameterizedTypeReference<>() {};
    private final RestClient client;
    private final KnowledgeProperties properties;

    public BailianEmbeddingProvider(@Qualifier("knowledgeEmbeddingRestClient") RestClient client,
                                    KnowledgeProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    @Override
    public List<List<Double>> embedAll(List<String> texts) {
        validateConfiguration();
        if (texts == null || texts.isEmpty() || texts.stream().anyMatch(text -> text == null || text.isBlank())) {
            throw new IllegalArgumentException("Embedding input must contain non-blank text");
        }
        List<List<Double>> result = new ArrayList<>(texts.size());
        int batchSize = properties.getEmbedding().getBatchSize();
        for (int offset = 0; offset < texts.size(); offset += batchSize) {
            List<String> batch = texts.subList(offset, Math.min(texts.size(), offset + batchSize));
            Map<String, Object> response = invoke(batch);
            Object data = response == null ? null : response.get("data");
            if (!(data instanceof List<?> rows) || rows.size() != batch.size()) {
                throw new IllegalStateException("Bailian returned an incomplete embedding batch");
            }
            List<VectorRow> ordered = new ArrayList<>(rows.size());
            for (Object item : rows) {
                if (!(item instanceof Map<?, ?> row) || !(row.get("index") instanceof Number index)
                        || !(row.get("embedding") instanceof List<?> values)) {
                    throw new IllegalStateException("Bailian embedding response is malformed");
                }
                if (values.size() != dimensions()) {
                    throw new IllegalStateException("Bailian embedding dimensions " + values.size()
                            + " do not match configured dimensions " + dimensions());
                }
                List<Double> vector = values.stream().map(value -> {
                    if (!(value instanceof Number number)) {
                        throw new IllegalStateException("Bailian embedding contains a non-numeric value");
                    }
                    double numeric = number.doubleValue();
                    if (!Double.isFinite(numeric)) {
                        throw new IllegalStateException("Bailian embedding contains a non-finite value");
                    }
                    return numeric;
                }).toList();
                ordered.add(new VectorRow(index.intValue(), vector));
            }
            ordered.sort(Comparator.comparingInt(VectorRow::index));
            for (int i = 0; i < ordered.size(); i++) {
                if (ordered.get(i).index() != i) {
                    throw new IllegalStateException("Bailian returned duplicate or missing embedding indexes");
                }
                result.add(ordered.get(i).vector());
            }
        }
        return List.copyOf(result);
    }

    private Map<String, Object> invoke(List<String> batch) {
        KnowledgeProperties.Embedding config = properties.getEmbedding();
        Map<String, Object> request = Map.of("model", modelName(), "input", batch,
                "dimensions", dimensions(), "encoding_format", "float");
        for (int attempt = 0; ; attempt++) {
            try {
                return client.post().uri("embeddings").contentType(MediaType.APPLICATION_JSON)
                        .headers(headers -> headers.setBearerAuth(config.getApiKey()))
                        .body(request).retrieve().body(RESPONSE);
            } catch (HttpClientErrorException.TooManyRequests | HttpServerErrorException
                     | ResourceAccessException failure) {
                if (attempt >= config.getMaxRetries()) {
                    throw new IllegalStateException("Bailian embedding request failed after "
                            + (attempt + 1) + " attempt(s)", failure);
                }
                long delay = Math.min(8000L, 500L * (1L << Math.min(attempt, 4)));
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted while retrying Bailian embedding request", interrupted);
                }
            }
        }
    }

    private void validateConfiguration() {
        KnowledgeProperties.Embedding config = properties.getEmbedding();
        if (!"bailian".equalsIgnoreCase(config.getProvider())) {
            throw new IllegalStateException("Unsupported embedding provider: " + config.getProvider());
        }
        if (config.getApiKey() == null || config.getApiKey().isBlank()) {
            throw new IllegalStateException("EMBEDDING_API_KEY is required for Bailian embedding");
        }
        if (config.getBaseUrl() == null || !config.getBaseUrl().startsWith("https://")
                || config.getBaseUrl().contains("YOUR_WORKSPACE_ID")) {
            throw new IllegalStateException("Set EMBEDDING_BASE_URL to your Singapore Bailian Workspace endpoint");
        }
        if (!"text-embedding-v4".equals(config.getModel())) {
            throw new IllegalStateException("BailianEmbeddingProvider supports text-embedding-v4 only");
        }
        if (config.getDimensions() != 1024) {
            throw new IllegalStateException("This deployment is pinned to text-embedding-v4 with 1024 dimensions");
        }
        if (config.getBatchSize() < 1 || config.getBatchSize() > 10
                || config.getTimeoutSeconds() < 1 || config.getMaxRetries() < 0 || config.getMaxRetries() > 5) {
            throw new IllegalStateException("Invalid Bailian batch, timeout or retry configuration");
        }
    }

    @Override public String providerName() { return "bailian"; }
    @Override public String modelName() { return properties.getEmbedding().getModel(); }
    @Override public int dimensions() { return properties.getEmbedding().getDimensions(); }
    private record VectorRow(int index, List<Double> vector) {}
}
