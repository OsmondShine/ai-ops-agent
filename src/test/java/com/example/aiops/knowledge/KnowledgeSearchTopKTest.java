package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
class KnowledgeSearchTopKTest {
    @Test void defaultsWhenOmitted() { assertThat(KnowledgeDocumentService.resolveTopK(null,5,10)).isEqualTo(5); }
    @Test void acceptsConfiguredRange() {
        assertThat(KnowledgeDocumentService.resolveTopK(3,5,10)).isEqualTo(3);
        assertThat(KnowledgeDocumentService.resolveTopK(10,5,10)).isEqualTo(10);
    }
    @Test void rejectsZeroAndAboveMaximum() {
        assertThatThrownBy(() -> KnowledgeDocumentService.resolveTopK(0,5,10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> KnowledgeDocumentService.resolveTopK(11,5,10)).isInstanceOf(IllegalArgumentException.class);
    }
}
