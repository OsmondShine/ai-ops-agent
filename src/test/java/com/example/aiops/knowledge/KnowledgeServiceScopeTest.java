package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import java.util.Map;
import org.junit.jupiter.api.Test;
class KnowledgeServiceScopeTest {
    @Test void strictScopeExcludesGlobalAndOtherServices() {
        assertThat(KnowledgeServiceScope.matches("ticket-order","ticket-order",false)).isTrue();
        assertThat(KnowledgeServiceScope.matches(null,"ticket-order",false)).isFalse();
        assertThat(KnowledgeServiceScope.matches("","ticket-order",false)).isFalse();
        assertThat(KnowledgeServiceScope.matches("payment-service","ticket-order",false)).isFalse();
        assertThat(KnowledgeServiceScope.sqlPredicate(false)).isEqualTo("v.service_name = ?");
        assertThat(KnowledgeServiceScope.elasticsearchFilter("ticket-order",false))
                .isEqualTo(Map.of("term",Map.of("service_name","ticket-order")));
    }
    @Test void globalIsIncludedOnlyWhenExplicitlyRequested() {
        assertThat(KnowledgeServiceScope.matches(null,"ticket-order",true)).isTrue();
        assertThat(KnowledgeServiceScope.matches("","ticket-order",true)).isTrue();
        assertThat(KnowledgeServiceScope.matches("payment-service","ticket-order",true)).isFalse();
        assertThat(KnowledgeServiceScope.sqlPredicate(true))
                .isEqualTo("(v.service_name = ? OR v.service_name IS NULL OR v.service_name = '')");
    }
}
