package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import com.example.aiops.context.ToolExecutionContext;
import java.util.Set;
import org.junit.jupiter.api.Test;
class KnowledgeAclPolicyTest {
    private ToolExecutionContext caller() {
        return new ToolExecutionContext("tenant-a", "alice", "staging",
                Set.of("OPS_KNOWLEDGE_READ", "OPS_LOGS_READ"), Set.of("ops"), Set.of("gateway"), 120, "run-1");
    }
    @Test
    void allowsOnlyMatchingEnvironmentServiceAndRequiredPermissions() {
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of("OPS_KNOWLEDGE_READ"), java.util.List.of(),
                "staging", "gateway", caller())).isTrue();
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of("OPS_IAM_ADMIN"), java.util.List(),
                "staging", "gateway", caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of(), java.util.List(), "production", "gateway", caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of(), java.util.List(), "staging", "billing", caller())).isFalse();
    }
    @Test
    void supportsUserRestrictedAndTenantWideDocuments() {
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of(), java.util.List.of("alice"), "staging", null, caller())).isTrue();
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of(), java.util.List.of("bob"), "staging", null, caller())).isFalse();
        assertThat(KnowledgeAclPolicy.visible(java.util.List.of(), java.util.List.of(), "staging", null, caller())).isTrue();
    }
}
