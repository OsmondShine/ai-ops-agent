package com.example.aiops.knowledge;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.config.properties.KnowledgeProperties;
import com.example.aiops.security.PermissionGuard;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/ops/knowledge")
public class KnowledgeController {
    private final KnowledgeDocumentService knowledge;
    private final OpsCallerContextProvider callers;
    private final PermissionGuard permissions;
    private final KnowledgeFileParser fileParser;
    private final KnowledgeProperties properties;

    public KnowledgeController(KnowledgeDocumentService knowledge, OpsCallerContextProvider callers,
                               PermissionGuard permissions, KnowledgeFileParser fileParser,
                               KnowledgeProperties properties) {
        this.knowledge = knowledge; this.callers = callers; this.permissions = permissions;
        this.fileParser = fileParser; this.properties = properties;
    }

    @PostMapping("/documents")
    public Map<String,Object> ingest(@RequestBody KnowledgeDocumentRequest request) {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_ADMIN");
        return knowledge.ingest(caller, request);
    }


    /**
     * Multipart upload endpoint for Markdown, DOCX and PDF documents.
     * Parsing is bounded by configured file and extracted-text limits. The
     * existing ingest pipeline remains the single path for ACL, versioning,
     * chunking, embeddings, Elasticsearch indexing and audit.
     */
    @Operation(summary = "Upload a knowledge document",
            description = "Select a local Markdown, Word or PDF file. externalKey is optional; the server generates one when omitted.")
    @PostMapping(value = "/documents/upload", consumes = "multipart/form-data")
    public Map<String,Object> upload(
            @Parameter(description = "Select a local .md, .markdown, .doc, .docx or .pdf file",
                    schema = @Schema(type = "string", format = "binary"))
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "externalKey", required = false) String externalKey,
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "serviceName", required = false) String serviceName,
            @RequestParam(value = "environment", required = false) String environment,
            @RequestParam("knowledgeType") String knowledgeType,
            @RequestParam(value = "requiredPermissions", required = false) List<String> requiredPermissions,
            @RequestParam(value = "allowedUserIds", required = false) List<String> allowedUserIds) {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_ADMIN");
        var parsed = fileParser.parse(file, properties.getMaxDocumentCharacters(), properties.getMaxUploadBytes());
        String documentTitle = title == null || title.isBlank() ? parsed.filename() : title.trim();
        String resolvedExternalKey = resolveExternalKey(externalKey);
        String sourceUri = "upload://" + parsed.filename();
        KnowledgeDocumentRequest request = new KnowledgeDocumentRequest(
                resolvedExternalKey, documentTitle, sourceUri, serviceName, environment, knowledgeType,
                parsed.content(), requiredPermissions, allowedUserIds);
        Map<String,Object> result = new java.util.LinkedHashMap<>(knowledge.ingest(caller, request));
        result.put("externalKey", resolvedExternalKey);
        result.put("filename", parsed.filename());
        result.put("format", parsed.format());
        result.put("originalSizeBytes", file.getSize());
        return result;
    }

    static String resolveExternalKey(String externalKey) {
        String value = externalKey == null || externalKey.isBlank()
                ? "upload-" + UUID.randomUUID()
                : externalKey.trim();
        if (value.length() > 128) {
            throw new IllegalArgumentException("externalKey must not exceed 128 characters");
        }
        return value;
    }

    @GetMapping("/documents")
    public List<Map<String,Object>> list() {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_ADMIN");
        return knowledge.list(caller);
    }

    @DeleteMapping("/documents/{documentId}")
    public Map<String,Object> delete(@PathVariable String documentId) {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_ADMIN");
        knowledge.delete(caller, documentId);
        return Map.of("documentId", documentId, "status", "DELETED");
    }

    @PostMapping("/search")
    public Map<String,Object> search(@RequestBody KnowledgeSearchRequest request) {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_READ");
        return knowledge.search(caller, request.query(), request.serviceName(), request.topK(),
                request.includeGlobal() != null && request.includeGlobal(), request.retrievalMode());
    }
}
