package com.example.aiops.knowledge;

import com.example.aiops.config.properties.KnowledgeProperties;
import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.security.SecurityAuditService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
public class KnowledgeDocumentService {
    private static final Set<String> TYPES = Set.of("SOP", "RUNBOOK", "INCIDENT", "ARCHITECTURE", "ALERT", "OTHER");
    private final JdbcTemplate jdbc;
    private final KnowledgeProperties properties;
    private final KnowledgeChunker chunker;
    private final KnowledgeEmbeddingClient embeddings;
    private final ElasticsearchKnowledgeIndex index;
    private final SecurityAuditService audit;
    private final JsonMapper json;
    private final TransactionTemplate transactions;

    public KnowledgeDocumentService(JdbcTemplate jdbc, KnowledgeProperties properties, KnowledgeChunker chunker,
            KnowledgeEmbeddingClient embeddings, ElasticsearchKnowledgeIndex index, SecurityAuditService audit,
            JsonMapper json, PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc; this.properties = properties; this.chunker = chunker; this.embeddings = embeddings;
        this.index = index; this.audit = audit; this.json = json;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public Map<String,Object> ingest(ToolExecutionContext caller, KnowledgeDocumentRequest request) {
        requireEnabled();
        validate(caller, request);
        List<String> requiredPermissions = normalized(request.requiredPermissions());
        List<String> allowedUsers = normalized(request.allowedUserIds());
        validateAcl(caller, requiredPermissions, allowedUsers);
        List<KnowledgeChunker.Chunk> chunks = chunker.chunk(request.content(), properties.getChunkSize(), properties.getChunkOverlap());
        if (chunks.isEmpty()) throw new IllegalArgumentException("Document has no indexable text");
        ReservedVersion reserved = transactions.execute(status -> reserveVersion(caller, request, requiredPermissions, allowedUsers));
        if (reserved == null) throw new IllegalStateException("Could not reserve knowledge document version");
        try {
            List<List<Double>> vectors = embeddings.embedAll(chunks.stream()
                    .map(KnowledgeChunker.Chunk::content).toList());
            index.index(caller.tenantId(), reserved.documentId(), reserved.version(), caller.environment(),
                    blankToNull(request.serviceName()), request.title(), request.sourceUri(),
                    request.knowledgeType().toUpperCase(), requiredPermissions, allowedUsers, chunks, vectors);
            String state = transactions.execute(status ->
                    activateVersion(caller.tenantId(), reserved.documentId(), reserved.version(), chunks.size()));
            if (!"ACTIVE".equals(state)) {
                index.deleteDocumentVersion(caller.tenantId(), reserved.documentId(), reserved.version());
            }
            audit.append(caller.tenantId(), caller.userId(), "KNOWLEDGE_DOCUMENT_INGESTED", reserved.documentId(),
                    Map.of("version", reserved.version(), "chunkCount", chunks.size(), "status", state,
                            "contentHash", sha256(request.content())));
            return Map.of("documentId", reserved.documentId(), "version", reserved.version(), "status", state,
                    "chunkCount", chunks.size(), "contentHash", sha256(request.content()));
        } catch (RuntimeException failure) {
            transactions.executeWithoutResult(status -> markFailed(caller.tenantId(), reserved.documentId(), reserved.version()));
            try {
                index.deleteDocumentVersion(caller.tenantId(), reserved.documentId(), reserved.version());
            } catch (RuntimeException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    public Map<String,Object> search(ToolExecutionContext caller, String query, String serviceName, Integer requestedTopK) {
        return search(caller, query, serviceName, requestedTopK, false, "CHUNK");
    }

    public Map<String,Object> search(ToolExecutionContext caller, String query, String serviceName,
            Integer requestedTopK, boolean includeGlobal, String requestedMode) {
        requireEnabled();
        if (query == null || query.isBlank() || query.length() > 2000)
            throw new IllegalArgumentException("Knowledge query must contain 1 to 2000 characters");
        if (serviceName == null || serviceName.isBlank()) throw new IllegalArgumentException("serviceName is required");
        caller.requireService(serviceName);
        KnowledgeRetrievalMode mode = KnowledgeRetrievalMode.parse(requestedMode);
        int topK = resolveTopK(requestedTopK, properties.getDefaultTopK(), properties.getMaxTopK());

        String candidateSql = """
                SELECT v.document_id,v.version,v.environment,v.service_name,
                       v.required_permissions_json,v.allowed_user_ids_json
                  FROM agent_knowledge_source s
                  JOIN agent_knowledge_document_version v
                    ON v.tenant_id=s.tenant_id AND v.document_id=s.document_id
                   AND v.version=s.current_version AND v.status='ACTIVE'
                 WHERE s.tenant_id=? AND v.environment=?
                   AND """ + KnowledgeServiceScope.sqlPredicate(includeGlobal) + """
                 ORDER BY v.updated_at DESC LIMIT 501
                """;
        List<AllowedRow> candidates = jdbc.query(candidateSql,
                (rs,n) -> new AllowedRow(rs.getString("document_id"), rs.getInt("version"),
                rs.getString("environment"), rs.getString("service_name"),
                parseList(rs.getString("required_permissions_json")), parseList(rs.getString("allowed_user_ids_json"))),
                caller.tenantId(), caller.environment(), serviceName);
        boolean candidateDocumentLimitReached = candidates.size() > 500;
        if (candidateDocumentLimitReached) candidates = candidates.subList(0, 500);
        List<ElasticsearchKnowledgeIndex.AllowedDocument> allowed = candidates.stream()
                .filter(row -> KnowledgeAclPolicy.visible(row.requiredPermissions(), row.allowedUserIds(),
                        row.environment(), row.serviceName(), caller))
                .map(row -> new ElasticsearchKnowledgeIndex.AllowedDocument(row.documentId(), row.version())).toList();
        if (allowed.isEmpty()) {
            auditSearch(caller, query, 0);
            return searchResponse(query, serviceName, mode, includeGlobal, candidateDocumentLimitReached,
                    List.of(), List.of());
        }

        List<Double> vector = embeddings.embed(query);
        int retrievalLimit = mode == KnowledgeRetrievalMode.DOCUMENT
                ? Math.max(topK, properties.getCandidateK()) : topK;
        List<KnowledgeSearchHit> hits = index.search(caller.tenantId(), caller.environment(), serviceName,
                includeGlobal, allowed, query, vector, retrievalLimit);

        List<Map<String,Object>> chunkResults = new ArrayList<>();
        List<Map<String,Object>> documentResults = List.of();
        if (mode == KnowledgeRetrievalMode.CHUNK) {
            for (int i = 0; i < hits.size(); i++) {
                KnowledgeSearchHit hit = hits.get(i);
                chunkResults.add(Map.of("citationId", "K" + (i + 1), "title", hit.title(), "sourceUri", hit.sourceUri(),
                        "sectionPath", hit.sectionPath(), "documentId", hit.documentId(),
                        "documentVersion", hit.documentVersion(), "chunkId", hit.chunkId(),
                        "excerpt", hit.content(), "score", hit.score()));
            }
        } else {
            documentResults = KnowledgeSearchResultAssembler.toDocuments(hits, topK);
        }
        int resultCount = mode == KnowledgeRetrievalMode.DOCUMENT ? documentResults.size() : chunkResults.size();
        auditSearch(caller, query, resultCount);
        return searchResponse(query, serviceName, mode, includeGlobal, candidateDocumentLimitReached,
                chunkResults, documentResults);
    }

    static int resolveTopK(Integer requestedTopK, int defaultTopK, int maxTopK) {
        int topK = requestedTopK == null ? defaultTopK : requestedTopK;
        if (topK < 1 || topK > maxTopK)
            throw new IllegalArgumentException("topK must be between 1 and " + maxTopK);
        return topK;
    }

    private Map<String,Object> searchResponse(String query, String serviceName, KnowledgeRetrievalMode mode,
            boolean includeGlobal, boolean candidateDocumentLimitReached, List<Map<String,Object>> hits,
            List<Map<String,Object>> documents) {
        Map<String,Object> response = new java.util.LinkedHashMap<>();
        response.put("query", query);
        response.put("serviceName", serviceName);
        response.put("retrieval", "hybrid-rrf");
        response.put("retrievalMode", mode.name());
        response.put("includeGlobal", includeGlobal);
        response.put("candidateDocumentLimitReached", candidateDocumentLimitReached);
        response.put("hits", hits);
        response.put("documents", documents);
        return response;
    }

    public List<Map<String,Object>> list(ToolExecutionContext caller) {
        return jdbc.query("""
                SELECT s.document_id,s.external_key,v.version,v.title,v.source_uri,v.service_name,
                       v.environment,v.knowledge_type,v.status,v.chunk_count,v.content_hash,v.updated_at
                  FROM agent_knowledge_source s
                  JOIN agent_knowledge_document_version v
                    ON v.tenant_id=s.tenant_id AND v.document_id=s.document_id
                   AND v.version=(SELECT MAX(v2.version) FROM agent_knowledge_document_version v2
                                   WHERE v2.tenant_id=s.tenant_id AND v2.document_id=s.document_id)
                 WHERE s.tenant_id=? ORDER BY v.updated_at DESC LIMIT 200
                """, (rs,n) -> Map.ofEntries(
                Map.entry("documentId", rs.getString("document_id")),
                Map.entry("externalKey", rs.getString("external_key")),
                Map.entry("version", rs.getInt("version")),
                Map.entry("title", rs.getString("title")),
                Map.entry("sourceUri", rs.getString("source_uri")),
                Map.entry("serviceName", rs.getString("service_name") == null ? "" : rs.getString("service_name")),
                Map.entry("environment", rs.getString("environment")),
                Map.entry("knowledgeType", rs.getString("knowledge_type")),
                Map.entry("status", rs.getString("status")),
                Map.entry("chunkCount", rs.getInt("chunk_count")),
                Map.entry("contentHash", rs.getString("content_hash")),
                Map.entry("updatedAt", rs.getTimestamp("updated_at").toInstant().toString())),
                caller.tenantId());
    }

    public void delete(ToolExecutionContext caller, String documentId) {
        Integer changed = transactions.execute(status -> {
            List<String> sources = jdbc.query("""
                    SELECT document_id FROM agent_knowledge_source
                     WHERE tenant_id=? AND document_id=? FOR UPDATE
                    """, (rs,n) -> rs.getString(1), caller.tenantId(), documentId);
            if (sources.isEmpty()) return 0;
            int count = jdbc.update("""
                    UPDATE agent_knowledge_document_version SET status='DELETED',updated_at=CURRENT_TIMESTAMP(6)
                     WHERE tenant_id=? AND document_id=? AND status IN ('ACTIVE','PROCESSING','SUPERSEDED','FAILED')
                    """, caller.tenantId(), documentId);
            jdbc.update("""
                    UPDATE agent_knowledge_source SET current_version=0,deleted_at=CURRENT_TIMESTAMP(6),
                           updated_at=CURRENT_TIMESTAMP(6)
                     WHERE tenant_id=? AND document_id=?
                    """, caller.tenantId(), documentId);
            return count;
        });
        if (changed == null || changed == 0) throw new IllegalArgumentException("Knowledge document not found");
        index.deleteDocument(caller.tenantId(), documentId);
        audit.append(caller.tenantId(), caller.userId(), "KNOWLEDGE_DOCUMENT_DELETED", documentId, Map.of("versions", changed));
    }

    private ReservedVersion reserveVersion(ToolExecutionContext caller, KnowledgeDocumentRequest request,
            List<String> requiredPermissions, List<String> allowedUsers) {
        jdbc.update("INSERT IGNORE INTO agent_knowledge_source(tenant_id,external_key,document_id) VALUES(?,?,?)",
                caller.tenantId(), request.externalKey(), UUID.randomUUID().toString());
        String documentId = jdbc.queryForObject("""
                SELECT document_id FROM agent_knowledge_source WHERE tenant_id=? AND external_key=? FOR UPDATE
                """, String.class, caller.tenantId(), request.externalKey());
        jdbc.update("UPDATE agent_knowledge_source SET deleted_at=NULL WHERE tenant_id=? AND document_id=?",
                caller.tenantId(), documentId);
        Integer latest = jdbc.queryForObject("""
                SELECT COALESCE(MAX(version),0) FROM agent_knowledge_document_version WHERE tenant_id=? AND document_id=?
                """, Integer.class, caller.tenantId(), documentId);
        int version = (latest == null ? 0 : latest) + 1;
        jdbc.update("""
                INSERT INTO agent_knowledge_document_version(
                    tenant_id,document_id,version,title,source_uri,service_name,environment,knowledge_type,
                    status,content_hash,required_permissions_json,allowed_user_ids_json,created_by,updated_by)
                VALUES(?,?,?,?,?,?,?,?,'PROCESSING',?,CAST(? AS JSON),CAST(? AS JSON),?,?)
                """, caller.tenantId(), documentId, version, request.title(), request.sourceUri(),
                blankToNull(request.serviceName()), caller.environment(), request.knowledgeType().toUpperCase(),
                sha256(request.content()), write(requiredPermissions), write(allowedUsers), caller.userId(), caller.userId());
        return new ReservedVersion(documentId, version);
    }

    private String activateVersion(String tenantId, String documentId, int version, int chunkCount) {
        List<SourceState> sourceRows = jdbc.query("""
                SELECT current_version,deleted_at FROM agent_knowledge_source
                 WHERE tenant_id=? AND document_id=? FOR UPDATE
                """, (rs,n) -> new SourceState(rs.getInt("current_version"), rs.getTimestamp("deleted_at") != null),
                tenantId, documentId);
        if (sourceRows.isEmpty()) throw new IllegalStateException("Knowledge source disappeared during activation");
        SourceState source = sourceRows.get(0);
        if (source.deleted()) {
            jdbc.update("""
                    UPDATE agent_knowledge_document_version SET status='DELETED',updated_at=CURRENT_TIMESTAMP(6)
                     WHERE tenant_id=? AND document_id=? AND version=? AND status='PROCESSING'
                    """, tenantId, documentId, version);
            return "DELETED";
        }
        Integer current = source.currentVersion();
        if (current != null && current >= version) {
            jdbc.update("""
                    UPDATE agent_knowledge_document_version SET status='SUPERSEDED',updated_at=CURRENT_TIMESTAMP(6)
                     WHERE tenant_id=? AND document_id=? AND version=? AND status='PROCESSING'
                    """, tenantId, documentId, version);
            return "SUPERSEDED";
        }
        jdbc.update("""
                UPDATE agent_knowledge_document_version SET status='SUPERSEDED',updated_at=CURRENT_TIMESTAMP(6)
                 WHERE tenant_id=? AND document_id=? AND status='ACTIVE'
                """, tenantId, documentId);
        int changed = jdbc.update("""
                UPDATE agent_knowledge_document_version SET status='ACTIVE',chunk_count=?,updated_at=CURRENT_TIMESTAMP(6)
                 WHERE tenant_id=? AND document_id=? AND version=? AND status='PROCESSING'
                """, chunkCount, tenantId, documentId, version);
        if (changed != 1) throw new IllegalStateException("Knowledge version activation lost its state");
        jdbc.update("UPDATE agent_knowledge_source SET current_version=?,updated_at=CURRENT_TIMESTAMP(6) WHERE tenant_id=? AND document_id=?",
                version, tenantId, documentId);
        return "ACTIVE";
    }

    private void markFailed(String tenantId, String documentId, int version) {
        jdbc.update("""
                UPDATE agent_knowledge_document_version SET status='FAILED',updated_at=CURRENT_TIMESTAMP(6)
                 WHERE tenant_id=? AND document_id=? AND version=? AND status='PROCESSING'
                """, tenantId, documentId, version);
    }

    private void validate(ToolExecutionContext caller, KnowledgeDocumentRequest request) {
        if (request == null || caller == null) throw new IllegalArgumentException("Knowledge request and caller are required");
        if (blank(request.externalKey()) || request.externalKey().length() > 128
                || blank(request.title()) || request.title().length() > 256
                || blank(request.sourceUri()) || request.sourceUri().length() > 1024
                || blank(request.content()) || request.content().length() > properties.getMaxDocumentCharacters()
                || blank(request.knowledgeType()) || !TYPES.contains(request.knowledgeType().toUpperCase()))
            throw new IllegalArgumentException("Invalid knowledge document metadata or content size");
        if (request.serviceName() != null && !request.serviceName().isBlank()) caller.requireService(request.serviceName());
        if (request.environment() != null && !request.environment().isBlank()
                && !caller.environment().equals(request.environment()))
            throw new SecurityException("Knowledge document environment must match caller scope");
    }

    private void validateAcl(ToolExecutionContext caller, List<String> required, List<String> users) {
        for (String permission : required) {
            Integer found = jdbc.queryForObject("SELECT COUNT(*) FROM agent_iam_permission WHERE permission_key=? AND privileged=0",
                    Integer.class, permission);
            if (found == null || found == 0) throw new IllegalArgumentException("Unknown or privileged ACL permission");
        }
        for (String user : users) {
            Integer found = jdbc.queryForObject("SELECT COUNT(*) FROM agent_iam_user WHERE tenant_id=? AND user_id=?",
                    Integer.class, caller.tenantId(), user);
            if (found == null || found == 0) throw new IllegalArgumentException("ACL user is outside the tenant");
        }
    }

    private List<String> normalized(List<String> values) {
        if (values == null || values.isEmpty()) return List.of();
        if (values.size() > 50) throw new IllegalArgumentException("Knowledge ACL list is too large");
        return values.stream().filter(value -> value != null && !value.isBlank()).map(String::trim).distinct().sorted().toList();
    }

    private List<String> parseList(String value) {
        try { return value == null ? List.of() : json.readValue(value, List.class); }
        catch (Exception ex) { throw new IllegalStateException("Stored knowledge ACL is invalid", ex); }
    }

    private String write(Object value) {
        try { return json.writeValueAsString(value); }
        catch (Exception ex) { throw new IllegalStateException("Cannot serialize knowledge ACL", ex); }
    }

    private void auditSearch(ToolExecutionContext caller, String query, int count) {
        audit.append(caller.tenantId(), caller.userId(), "KNOWLEDGE_SEARCH",
                caller.taskId().isBlank() ? "interactive" : caller.taskId(),
                Map.of("queryHash", sha256(query), "resultCount", count));
    }

    private void requireEnabled() {
        if (!properties.isEnabled()) throw new IllegalStateException("Knowledge RAG is disabled");
    }
    private String blankToNull(String value) { return value == null || value.isBlank() ? null : value; }
    private boolean blank(String value) { return value == null || value.isBlank(); }
    private String sha256(String value) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }
    private record ReservedVersion(String documentId, int version) {}
    private record SourceState(Integer currentVersion, boolean deleted) {}
    private record AllowedRow(String documentId, int version, String environment, String serviceName,
                              List<String> requiredPermissions, List<String> allowedUserIds) {}
}
