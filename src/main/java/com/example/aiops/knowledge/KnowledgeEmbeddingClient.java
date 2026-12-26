package com.example.aiops.knowledge;

import com.example.aiops.config.properties.KnowledgeProperties;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpServerErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;

@Component
public class KnowledgeEmbeddingClient {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeEmbeddingClient.class);
    private static final ParameterizedTypeReference<Map<String, Object>> RESPONSE = new ParameterizedTypeReference<>() {};
    private static final int BATCH_SIZE = 32;
    private static final int REMOTE_ATTEMPTS = 3;

    private final RestClient client;
    private final KnowledgeProperties properties;
    /**
     * 远程 embedding 提供方不可用时（模型不存在、网络握手失败等），auto 模式会永久切到本地兜底实现，
     * 避免每次上传/检索都重复等待超时。volatile 保证并发请求能看到切换结果。
     */
    private volatile boolean remoteUnavailable;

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
        String provider = provider();
        if ("local".equals(provider)) return localEmbedAll(texts);
        if (!"remote".equals(provider) && remoteUnavailable) return localEmbedAll(texts);
        try {
            return remoteEmbedAll(texts);
        } catch (RuntimeException failure) {
            if (!"auto".equals(provider)) {
                throw new IllegalStateException("Embedding provider call failed: " + failure.getMessage(), failure);
            }
            remoteUnavailable = true;
            log.warn("Remote embedding provider unavailable (base-url={}, model={}): {}. "
                            + "Falling back to local deterministic hashing embedder (dimensions={}). "
                            + "Configure a working EMBEDDING_BASE_URL/EMBEDDING_MODEL or set EMBEDDING_PROVIDER=remote to disable fallback.",
                    properties.getEmbedding().getBaseUrl(), properties.getEmbedding().getModel(),
                    failure.getMessage(), properties.getEmbedding().getDimensions());
            return localEmbedAll(texts);
        }
    }

    private String provider() {
        String value = properties.getEmbedding().getProvider();
        if (value == null || value.isBlank()) return "auto";
        value = value.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "auto", "remote", "local" -> value;
            default -> throw new IllegalStateException("Unsupported embedding provider: " + value);
        };
    }

    private List<List<Double>> remoteEmbedAll(List<String> texts) {
        List<List<Double>> result = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += BATCH_SIZE) {
            List<String> batch = texts.subList(start, Math.min(texts.size(), start + BATCH_SIZE));
            Map<String,Object> response = postBatch(batch);
            List<Map<String,Object>> rows = extractRows(response, batch.size());
            List<VectorRow> vectors = new ArrayList<>(rows.size());
            for (int position = 0; position < rows.size(); position++) {
                Map<String,Object> row = rows.get(position);
                if (!(row.get("embedding") instanceof List<?> values)) {
                    throw new IllegalStateException("Embedding provider response is malformed");
                }
                if (values.size() != properties.getEmbedding().getDimensions()) {
                    throw new IllegalStateException("Embedding dimensions " + values.size()
                            + " do not match configured index dimensions " + properties.getEmbedding().getDimensions());
                }
                int index = row.get("index") instanceof Number number ? number.intValue() : position;
                List<Double> vector = values.stream().map(value -> {
                    if (!(value instanceof Number number)) throw new IllegalStateException("Embedding contains a non-numeric value");
                    double v = number.doubleValue();
                    if (!Double.isFinite(v)) throw new IllegalStateException("Embedding contains a non-finite value");
                    return v;
                }).toList();
                vectors.add(new VectorRow(index, vector));
            }
            vectors.sort(Comparator.comparingInt(VectorRow::index));
            for (int i = 0; i < vectors.size(); i++) {
                if (vectors.get(i).index() != i) throw new IllegalStateException("Embedding provider returned duplicate or missing indexes");
                result.add(vectors.get(i).vector());
            }
        }
        return List.copyOf(result);
    }

    private Map<String,Object> postBatch(List<String> batch) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= REMOTE_ATTEMPTS; attempt++) {
            try {
                Map<String,Object> response = client.post().uri("embeddings").contentType(MediaType.APPLICATION_JSON)
                        .headers(this::applyAuthentication)
                        .body(Map.of("model", properties.getEmbedding().getModel(), "input", batch,
                                "dimensions", properties.getEmbedding().getDimensions()))
                        .retrieve().body(RESPONSE);
                if (response == null) throw new IllegalStateException("Embedding provider returned an empty response");
                return response;
            } catch (HttpClientErrorException failure) {
                // 4xx（例如模型不存在）重试没有意义，直接抛出。
                throw failure;
            } catch (ResourceAccessException | HttpServerErrorException failure) {
                lastFailure = failure;
                if (attempt < REMOTE_ATTEMPTS) {
                    try {
                        Thread.sleep(400L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw failure;
                    }
                }
            }
        }
        throw lastFailure == null ? new IllegalStateException("Embedding provider call failed") : lastFailure;
    }

    /**
     * 兼容标准 OpenAI 响应 {"data":[...]} 与 ModelScope 网关的嵌套响应 {"data":{"data":[...]}}。
     */
    private List<Map<String,Object>> extractRows(Map<String,Object> response, int expectedSize) {
        Object data = response == null ? null : response.get("data");
        if (data instanceof Map<?,?> nested) data = nested.get("data");
        if (!(data instanceof List<?> values) || values.size() != expectedSize) {
            throw new IllegalStateException("Embedding provider returned an incomplete vector batch");
        }
        List<Map<String,Object>> rows = new ArrayList<>(values.size());
        for (Object item : values) {
            if (!(item instanceof Map<?,?> row)) throw new IllegalStateException("Embedding provider response is malformed");
            Map<String,Object> normalized = new LinkedHashMap<>();
            row.forEach((key, value) -> normalized.put(String.valueOf(key), value));
            rows.add(normalized);
        }
        return rows;
    }

    /**
     * 本地兜底向量化：基于字符/词 n-gram 的带符号特征哈希（feature hashing），
     * 输出维度与 ES dense_vector 索引一致且做 L2 归一化。
     * 远程 embedding 网关不可用（如 ModelScope API-Inference 不再提供 embedding 模型）时，
     * 保证知识库上传与混合检索仍可离线工作；同一文本的结果稳定可复现。
     */
    private List<List<Double>> localEmbedAll(List<String> texts) {
        List<List<Double>> result = new ArrayList<>(texts.size());
        for (String text : texts) result.add(localEmbed(text));
        return List.copyOf(result);
    }

    private List<Double> localEmbed(String text) {
        int dimensions = Math.max(1, properties.getEmbedding().getDimensions());
        double[] vector = new double[dimensions];
        for (String token : tokens(text)) {
            byte[] digest = sha256(token);
            int hash = ((digest[0] & 0xff) << 24) | ((digest[1] & 0xff) << 16)
                    | ((digest[2] & 0xff) << 8) | (digest[3] & 0xff);
            int index = Math.floorMod(hash, dimensions);
            double sign = (digest[4] & 1) == 0 ? 1.0 : -1.0;
            vector[index] += sign;
        }
        double norm = 0.0d;
        for (double value : vector) norm += value * value;
        if (norm == 0.0d) {
            byte[] digest = sha256(text);
            int hash = ((digest[0] & 0xff) << 24) | ((digest[1] & 0xff) << 16)
                    | ((digest[2] & 0xff) << 8) | (digest[3] & 0xff);
            vector[Math.floorMod(hash, dimensions)] = 1.0d;
            norm = 1.0d;
        }
        double scale = 1.0d / Math.sqrt(norm);
        List<Double> result = new ArrayList<>(dimensions);
        for (double value : vector) result.add(value * scale);
        return List.copyOf(result);
    }

    private List<String> tokens(String text) {
        List<String> tokens = new ArrayList<>();
        String lower = text.toLowerCase(Locale.ROOT);
        StringBuilder word = new StringBuilder();
        StringBuilder cjk = new StringBuilder();
        for (int offset = 0; offset < lower.length(); ) {
            int codePoint = lower.codePointAt(offset);
            offset += Character.charCount(codePoint);
            boolean han = Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN;
            if (han) {
                flushWord(word, tokens);
                cjk.appendCodePoint(codePoint);
                continue;
            }
            flushCjk(cjk, tokens);
            if (Character.isLetterOrDigit(codePoint)) {
                word.appendCodePoint(codePoint);
            } else {
                flushWord(word, tokens);
            }
        }
        flushWord(word, tokens);
        flushCjk(cjk, tokens);
        return tokens;
    }

    private void flushWord(StringBuilder word, List<String> tokens) {
        if (word.isEmpty()) return;
        String value = word.toString();
        tokens.add("w:" + value);
        if (value.length() > 3) {
            for (int i = 0; i + 3 <= value.length(); i++) tokens.add("g:" + value.substring(i, i + 3));
        }
        word.setLength(0);
    }

    private void flushCjk(StringBuilder cjk, List<String> tokens) {
        if (cjk.isEmpty()) return;
        String value = cjk.toString();
        for (int i = 0; i < value.length(); i++) tokens.add("c:" + value.charAt(i));
        for (int i = 0; i + 2 <= value.length(); i++) tokens.add("b:" + value.substring(i, i + 2));
        cjk.setLength(0);
    }

    private byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private void applyAuthentication(HttpHeaders headers) {
        String key = properties.getEmbedding().getApiKey();
        if (key != null && !key.isBlank()) headers.setBearerAuth(key);
    }

    private record VectorRow(int index, List<Double> vector) {}
}
