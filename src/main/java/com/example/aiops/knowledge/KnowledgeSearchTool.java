package com.example.aiops.knowledge;

import com.example.aiops.context.ToolExecutionContext;
import com.example.aiops.tool.AgentTool;
import com.example.aiops.tool.ToolDescriptor;
import com.example.aiops.tool.ToolRiskLevel;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class KnowledgeSearchTool implements AgentTool {
    private final KnowledgeDocumentService knowledge;
    public KnowledgeSearchTool(KnowledgeDocumentService knowledge) { this.knowledge = knowledge; }

    @Override
    public ToolDescriptor descriptor() {
        return new ToolDescriptor("search_operational_knowledge",
                "Search tenant-authorized operational runbooks, SOPs, architecture documents and incident postmortems. "
                        + "Use for durable knowledge, not current metrics, logs or cluster state. Cite returned citationId values such as [K1].",
                ToolRiskLevel.READ_ONLY, Set.of("OPS_KNOWLEDGE_READ"), Duration.ofSeconds(20));
    }

    @Override
    public Map<String,Object> execute(Map<String,Object> arguments, ToolExecutionContext context) {
        Object query = arguments.get("query");
        Object service = arguments.get("serviceName");
        Object topK = arguments.get("topK");
        if (!(query instanceof String q) || !(service instanceof String s))
            throw new IllegalArgumentException("query and serviceName are required");
        Integer count = topK instanceof Number number ? number.intValue() : null;
        return knowledge.search(context, q, s, count);
    }
}
