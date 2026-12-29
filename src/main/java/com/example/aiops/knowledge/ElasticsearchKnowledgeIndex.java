package com.example.aiops.knowledge;

import com.example.aiops.config.properties.KnowledgeProperties;
import com.example.aiops.config.properties.ElasticsearchProperties;
import org.springframework.http.HttpHeaders;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Repository;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

@Repository
public class ElasticsearchKnowledgeIndex {
    private static final ParameterizedTypeReference<Map<String,Object>> MAP_TYPE = new ParameterizedTypeReference<>() {};
    /**
     * Share of query terms a chunk must match in the lexical branch. The index uses the
     * standard analyzer (no IK plugin), so Chinese text is split into single characters and
     * operator=or matches almost every chunk; 80% was calibrated on the local corpus
     * (irrelevant queries such as "ES 故障排查" drop from 11 hits to 0 while real queries keep
     * 2-12 hits).
     */
    static final String LEXICAL_MINIMUM_SHOULD_MATCH = "80%";
    private final RestClient client;
    private final KnowledgeProperties properties;
    private final JsonMapper json;
    private final ElasticsearchProperties elasticsearchProperties;

    public ElasticsearchKnowledgeIndex(@Qualifier("knowledgeIndexRestClient") RestClient client,
            KnowledgeProperties properties, ElasticsearchProperties elasticsearchProperties, JsonMapper json) {
        this.client = client; this.properties = properties; this.elasticsearchProperties = elasticsearchProperties; this.json = json;
    }

    public void index(String tenantId, String documentId, int version, String environment, String serviceName,
            String title, String sourceUri, String knowledgeType, List<String> requiredPermissions,
            List<String> allowedUserIds, List<KnowledgeChunker.Chunk> chunks, List<List<Double>> vectors) {
        if (chunks.size() != vectors.size()) throw new IllegalArgumentException("Chunk/vector count mismatch");
        ensureIndex();
        StringBuilder bulk = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            KnowledgeChunker.Chunk chunk = chunks.get(i);
            Map<String,Object> source = new LinkedHashMap<>();
            source.put("tenant_id", tenantId);
            source.put("document_id", documentId);
            source.put("document_version", version);
            source.put("chunk_id", documentId + ":" + version + ":" + chunk.number());
            source.put("chunk_number", chunk.number());
            source.put("environment", environment);
            source.put("service_name", serviceName == null ? "" : serviceName);
            source.put("knowledge_type", knowledgeType);
            source.put("title", title);
            source.put("source_uri", sourceUri);
            source.put("section_path", chunk.sectionPath());
            source.put("content", chunk.content());
            source.put("content_hash", chunk.contentHash());
            source.put("required_permissions", requiredPermissions);
            source.put("allowed_user_ids", allowedUserIds);
            source.put("embedding", vectors.get(i));
            String id = sha256(tenantId + ":" + documentId + ":" + version + ":" + chunk.number());
            bulk.append(write(Map.of("index", Map.of("_id", id)))).append('\n');
            bulk.append(write(source)).append('\n');
        }
        Map<String,Object> response = client.post().uri("/{index}/_bulk?refresh=wait_for", properties.getIndexName())
                .headers(this::applyAuthentication).contentType(MediaType.parseMediaType("application/x-ndjson")).body(bulk.toString())
                .retrieve().body(MAP_TYPE);
        if (response == null || Boolean.TRUE.equals(response.get("errors")))
            throw new IllegalStateException("Elasticsearch bulk indexing failed");
    }

    public List<KnowledgeSearchHit> search(String tenantId, String environment, String serviceName,
            List<AllowedDocument> allowedDocuments, String query, List<Double> vector, int topK) {
        if (allowedDocuments.isEmpty()) return List.of();
        ensureIndex();
        List<Object> filters = filters(tenantId, environment, serviceName, allowedDocuments);
        Map<String,Object> lexicalBody = Map.of("size", properties.getCandidateK(),
                "min_score", properties.getMinLexicalScore(),
                "_source", Map.of("excludes", List.of("embedding")),
                "query", Map.of("bool", Map.of("filter", filters,
                        "must", List.of(Map.of("multi_match", Map.of("query", query,
                                "fields", List.of("title^3", "content", "section_path"),
                                "type", "best_fields", "operator", "or",
                                "minimum_should_match", LEXICAL_MINIMUM_SHOULD_MATCH))))));
        Map<String,Object> vectorBody = Map.of("size", properties.getCandidateK(),
                "_source", Map.of("excludes", List.of("embedding")),
                "knn", Map.of("field", "embedding", "query_vector", vector, "k", properties.getCandidateK(),
                        "num_candidates", Math.max(100, properties.getCandidateK() * 4),
                        "similarity", properties.getMinSimilarity(),
                        "filter", Map.of("bool", Map.of("filter", filters))));
        List<Map<String,Object>> lexical = hits(client.post().uri("/{index}/_search", properties.getIndexName())
                .headers(this::applyAuthentication).contentType(MediaType.APPLICATION_JSON).body(lexicalBody).retrieve().body(MAP_TYPE));
        List<Map<String,Object>> semantic = hits(client.post().uri("/{index}/_search", properties.getIndexName())
                .headers(this::applyAuthentication).contentType(MediaType.APPLICATION_JSON).body(vectorBody).retrieve().body(MAP_TYPE));
        Map<String,Ranked> fused = new HashMap<>();
        addRanked(fused, lexical);
        addRanked(fused, semantic);
        return fused.values().stream().sorted(Comparator.comparingDouble(Ranked::score).reversed())
                .limit(topK).map(item -> toHit(item.source(), item.score())).toList();
    }

    public void deleteDocumentVersion(String tenantId, String documentId, int version) {
        deleteByQuery(List.of(Map.of("term", Map.of("tenant_id", tenantId)),
                Map.of("term", Map.of("document_id", documentId)),
                Map.of("term", Map.of("document_version", version))));
    }

    public void deleteDocument(String tenantId, String documentId) {
        deleteByQuery(List.of(Map.of("term", Map.of("tenant_id", tenantId)),
                Map.of("term", Map.of("document_id", documentId))));
    }

    private void deleteByQuery(List<Object> filters) {
        try {
            client.post().uri("/{index}/_delete_by_query?refresh=true&conflicts=proceed", properties.getIndexName())
                    .headers(this::applyAuthentication).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("query", Map.of("bool", Map.of("filter", filters))))
                    .retrieve().toBodilessEntity();
        } catch (HttpClientErrorException.NotFound ignored) { }
    }

    private List<Object> filters(String tenantId, String environment, String serviceName, List<AllowedDocument> docs) {
        List<Object> filters = new ArrayList<>();
        filters.add(Map.of("term", Map.of("tenant_id", tenantId)));
        filters.add(Map.of("term", Map.of("environment", environment)));
        if (serviceName != null && !serviceName.isBlank()) {
            filters.add(Map.of("bool", Map.of("should", List.of(
                    Map.of("term", Map.of("service_name", serviceName)),
                    Map.of("term", Map.of("service_name", ""))), "minimum_should_match", 1)));
        }
        List<Object> versions = docs.stream().map(doc -> (Object) Map.of("bool", Map.of("filter", List.of(
                Map.of("term", Map.of("document_id", doc.documentId())),
                Map.of("term", Map.of("document_version", doc.version())))))).toList();
        filters.add(Map.of("bool", Map.of("should", versions, "minimum_should_match", 1)));
        return filters;
    }

    private void ensureIndex() {
        try {
            client.head().uri("/{index}", properties.getIndexName()).headers(this::applyAuthentication).retrieve().toBodilessEntity();
            validateEmbeddingMapping();
            return;
        } catch (HttpClientErrorException.NotFound missing) {
            Map<String,Object> fields = new LinkedHashMap<>();
            fields.put("tenant_id", Map.of("type", "keyword"));
            fields.put("document_id", Map.of("type", "keyword"));
            fields.put("document_version", Map.of("type", "integer"));
            fields.put("chunk_id", Map.of("type", "keyword"));
            fields.put("chunk_number", Map.of("type", "integer"));
            fields.put("environment", Map.of("type", "keyword"));
            fields.put("service_name", Map.of("type", "keyword"));
            fields.put("knowledge_type", Map.of("type", "keyword"));
            fields.put("title", Map.of("type", "text", "fields", Map.of("keyword", Map.of("type", "keyword"))));
            fields.put("source_uri", Map.of("type", "keyword", "ignore_above", 1024));
            fields.put("section_path", Map.of("type", "text"));
            fields.put("content", Map.of("type", "text"));
            fields.put("content_hash", Map.of("type", "keyword"));
            fields.put("required_permissions", Map.of("type", "keyword"));
            fields.put("allowed_user_ids", Map.of("type", "keyword"));
            fields.put("embedding", Map.of("type", "dense_vector", "dims", properties.getEmbedding().getDimensions(),
                    "index", true, "similarity", "cosine"));
            client.put().uri("/{index}", properties.getIndexName()).headers(this::applyAuthentication).contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("mappings", Map.of("properties", fields))).retrieve().toBodilessEntity();
        }
    }

    private void validateEmbeddingMapping() {
        Map<String,Object> response = client.get().uri("/{index}/_mapping", properties.getIndexName())
                .headers(this::applyAuthentication).retrieve().body(MAP_TYPE);
        Object index = response == null ? null : response.get(properties.getIndexName());
        if (!(index instanceof Map<?,?> indexMap)
                || !(indexMap.get("mappings") instanceof Map<?,?> mappings)
                || !(mappings.get("properties") instanceof Map<?,?> fields)
                || !(fields.get("embedding") instanceof Map<?,?> embedding)
                || !(embedding.get("dims") instanceof Number dims)) {
            throw new IllegalStateException("Knowledge index is missing the embedding.dims mapping");
        }
        if (dims.intValue() != properties.getEmbedding().getDimensions()) {
            throw new IllegalStateException("Knowledge index '" + properties.getIndexName() + "' has "
                    + dims.intValue() + " dimensions, configured provider has "
                    + properties.getEmbedding().getDimensions()
                    + "; use a new index and re-embed source chunks rather than mixing vectors");
        }
    }

    private List<Map<String,Object>> hits(Map<String,Object> response) {
        if (response == null || !(response.get("hits") instanceof Map<?,?> hitMap)
                || !(hitMap.get("hits") instanceof List<?> values)) return List.of();
        List<Map<String,Object>> result = new ArrayList<>();
        for (Object value : values) {
            if (value instanceof Map<?,?> hit && hit.get("_source") instanceof Map<?,?> source) {
                Map<String,Object> row = new LinkedHashMap<>();
                source.forEach((key,item) -> row.put(Objects.toString(key), item));
                result.add(row);
            }
        }
        return result;
    }

    private void addRanked(Map<String,Ranked> fused, List<Map<String,Object>> hits) {
        for (int i = 0; i < hits.size(); i++) {
            Map<String,Object> source = hits.get(i);
            String id = Objects.toString(source.get("chunk_id"), "");
            if (id.isBlank()) continue;
            Ranked current = fused.get(id);
            double score = 1.0d / (60 + i + 1);
            fused.put(id, new Ranked(source, score + (current == null ? 0 : current.score())));
        }
    }

    private KnowledgeSearchHit toHit(Map<String,Object> source, double score) {
        return new KnowledgeSearchHit(Objects.toString(source.get("chunk_id"), ""),
                Objects.toString(source.get("document_id"), ""),
                ((Number) source.getOrDefault("document_version", 1)).intValue(),
                Objects.toString(source.get("title"), ""), Objects.toString(source.get("source_uri"), ""),
                Objects.toString(source.get("section_path"), ""), Objects.toString(source.get("content"), ""), score);
    }

    private void applyAuthentication(HttpHeaders headers) {
        if (elasticsearchProperties.getApiKey() != null && !elasticsearchProperties.getApiKey().isBlank()) {
            headers.set("Authorization", "ApiKey " + elasticsearchProperties.getApiKey());
        } else if (elasticsearchProperties.getUsername() != null && !elasticsearchProperties.getUsername().isBlank()) {
            headers.setBasicAuth(elasticsearchProperties.getUsername(), elasticsearchProperties.getPassword());
        }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (JacksonException ex) { throw new IllegalStateException("Cannot serialize knowledge index payload", ex); }
    }
    private String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }
    public record AllowedDocument(String documentId, int version) {}
    private record Ranked(Map<String,Object> source, double score) {}
}
