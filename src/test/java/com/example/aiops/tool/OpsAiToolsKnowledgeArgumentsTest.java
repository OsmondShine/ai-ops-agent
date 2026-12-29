package com.example.aiops.tool;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.assertThatCode;
import java.util.Map;
import org.junit.jupiter.api.Test;
class OpsAiToolsKnowledgeArgumentsTest {
    private final OpsAiTools tools = new OpsAiTools(null);
    @Test
    void acceptsOnlyBoundedKnowledgeSearchArguments() {
        assertThatCode(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "gateway upstream 5xx", "serviceName", "gateway", "topK", 5,
                        "includeGlobal", true, "retrievalMode", "DOCUMENT"))).doesNotThrowAnyException();
        assertThatCode(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "gateway upstream 5xx", "serviceName", "gateway"))).doesNotThrowAnyException();
    }
    @Test
    void rejectsTenantOverridesAndInvalidTopK() {
        assertThatThrownBy(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "x", "serviceName", "gateway", "tenantId", "tenant-b")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "x", "serviceName", "gateway", "topK", 99)))
                .isInstanceOf(IllegalArgumentException.class);
    }
    @Test
    void rejectsInvalidKnowledgeRetrievalOptions() {
        assertThatThrownBy(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "x", "serviceName", "gateway", "includeGlobal", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> tools.validateModelArguments("search_operational_knowledge",
                Map.of("query", "x", "serviceName", "gateway", "retrievalMode", "AUTO")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
