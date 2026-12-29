package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import org.junit.jupiter.api.Test;
class KnowledgeRetrievalModeTest {
    @Test void defaultsToChunkAndParsesDocumentCaseInsensitively() {
        assertThat(KnowledgeRetrievalMode.parse(null)).isEqualTo(KnowledgeRetrievalMode.CHUNK);
        assertThat(KnowledgeRetrievalMode.parse(" document ")).isEqualTo(KnowledgeRetrievalMode.DOCUMENT);
    }
    @Test void rejectsUnknownMode() {
        assertThatThrownBy(() -> KnowledgeRetrievalMode.parse("AUTO"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("CHUNK or DOCUMENT");
    }
}
