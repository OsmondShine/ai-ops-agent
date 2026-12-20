package com.example.aiops.knowledge;

import com.example.aiops.context.OpsCallerContextProvider;
import com.example.aiops.security.PermissionGuard;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/ops/knowledge")
public class KnowledgeController {
    private final KnowledgeDocumentService knowledge;
    private final OpsCallerContextProvider callers;
    private final PermissionGuard permissions;

    public KnowledgeController(KnowledgeDocumentService knowledge, OpsCallerContextProvider callers,
                               PermissionGuard permissions) {
        this.knowledge = knowledge; this.callers = callers; this.permissions = permissions;
    }

    @PostMapping("/documents")
    public Map<String,Object> ingest(@RequestBody KnowledgeDocumentRequest request) {
        var caller = callers.current();
        permissions.require(caller, "OPS_KNOWLEDGE_ADMIN");
        return knowledge.ingest(caller, request);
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
        return knowledge.search(caller, request.query(), request.serviceName(), request.topK());
    }
}
