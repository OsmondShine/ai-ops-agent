package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import com.example.aiops.context.ToolExecutionContext;
import java.util.Set;
import java.util.List;
import org.junit.jupiter.api.Test;
class KnowledgeAclPolicyTest {
    private ToolExecutionContext caller() {
        return new ToolExecutionContext("tenant-a", "alice", "staging",
                Set.of("OPS_KNOWLEDGE_READ", "OPS_LOGS_READ"), Set.of("ops"), Set.of("gateway"), 120, "run-1");
    }
    @Test
    void allowsOnlyMatchingEnvironmentServiceAndRequiredPermissions() {
        assertThat(KnowledgeAclPolicy.visible(List.of("OPS_KNOWLEDGE_READ"), List.of(),
                "staging", "gateway", caller())).isTrue();
        assertThat(KnowledgeAclPolicy.visible(List.of("OPS_IAM_ADMIN"), List.of(),
                "staging", "gateway", caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(List.of(), List.of(), "production", "gateway", caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(List.of(), List.of(), "staging", "billing", caller())).isFalse();
    }
    @Test
    void supportsUserRestrictedAndTenantWideDocuments() {
        assertThat(KnowledgeAclPolicy.visible(List.of(), List.of("alice"), "staging", null, caller())).isTrue();
        assertThat(KnowledgeAclPolicy.visible(List.of(), List.of("bob"), "staging", null, caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(List.of(), List.of(), "staging", null, caller())).isTrue();
    }
}
