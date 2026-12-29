package com.example.aiops.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.example.aiops.config.properties.KnowledgeProperties;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class KnowledgeDocumentServiceSearchTest {
    private final KnowledgeProperties properties = new KnowledgeProperties();
    private final KnowledgeDocumentService service = new KnowledgeDocumentService(
            null, properties, null, null, null, null, null, mock(PlatformTransactionManager.class));

    @Test
    void topKUsesDefaultWhenOmitted() {
        assertThat(KnowledgeDocumentService.resolveTopK(null, properties)).isEqualTo(5);
    }

    @Test
    void topKRejectsZeroAndOutOfRangeInsteadOfSilentlyClamping() {
        assertThat(KnowledgeDocumentService.resolveTopK(1, properties)).isEqualTo(1);
        assertThat(KnowledgeDocumentService.resolveTopK(10, properties)).isEqualTo(10);
        assertThatThrownBy(() -> KnowledgeDocumentService.resolveTopK(0, properties))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("topK");
        assertThatThrownBy(() -> KnowledgeDocumentService.resolveTopK(-1, properties))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("topK");
        assertThatThrownBy(() -> KnowledgeDocumentService.resolveTopK(11, properties))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("topK");
    }

    @Test
    void emptyResultIsMarkedAsUnmatchedWithThresholdNote() {
        Map<String, Object> body = service.searchResponse("知识库中ES故障排查有哪些文档", "ticket-order", false, List.of());

        assertThat(body.get("matched")).isEqualTo(false);
        assertThat(body.get("hits")).isEqualTo(List.of());
        assertThat((String) body.get("note")).contains("minSimilarity=0.72").contains("minLexicalScore=2.5");
    }

    @Test
    void nonEmptyResultIsMarkedAsMatchedWithoutNote() {
        Map<String, Object> hit = Map.of("citationId", "K1", "score", 0.03d);
        Map<String, Object> body = service.searchResponse("redis 慢查询", "ticket-order", false, List.of(hit));

        assertThat(body.get("matched")).isEqualTo(true);
        assertThat(body).doesNotContainKey("note");
        assertThat(body.get("hits")).isEqualTo(List.of(hit));
    }
}
