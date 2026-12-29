package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
class KnowledgeSearchResultAssemblerTest {
    @Test void groupsChunksByDocumentVersionAndKeepsSectionsAndCitations() {
        List<KnowledgeSearchHit> hits = List.of(
                new KnowledgeSearchHit("d1:1:1","d1",1,"ES Runbook","upload://es.md","Cluster health","cluster red",0.03),
                new KnowledgeSearchHit("d1:1:2","d1",1,"ES Runbook","upload://es.md","Shard recovery","unassigned shards",0.02),
                new KnowledgeSearchHit("d2:2:1","d2",2,"Other","upload://other.md","Overview","other evidence",0.01));
        List<Map<String,Object>> docs = KnowledgeSearchResultAssembler.toDocuments(hits,1);
        assertThat(docs).hasSize(1);
        assertThat(docs.get(0)).containsEntry("documentId","d1").containsEntry("documentVersion",1)
                .containsEntry("score",0.03);
        List<?> sections = (List<?>) docs.get(0).get("matchedSections");
        assertThat(sections).hasSize(2);
        assertThat(sections.get(0)).isEqualTo("Cluster health");
        assertThat(sections.get(1)).isEqualTo("Shard recovery");
        assertThat((List<?>)docs.get(0).get("citations")).hasSize(2);
    }
    @Test void doesNotMergeDifferentVersions() {
        List<KnowledgeSearchHit> hits = List.of(
                new KnowledgeSearchHit("d1:1:1","d1",1,"Runbook","upload://a.md","Old","old",0.03),
                new KnowledgeSearchHit("d1:2:1","d1",2,"Runbook","upload://a.md","New","new",0.04));
        assertThat(KnowledgeSearchResultAssembler.toDocuments(hits,5)).hasSize(2);
    }
}
