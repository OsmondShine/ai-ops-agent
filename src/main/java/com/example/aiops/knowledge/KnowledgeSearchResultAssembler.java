package com.example.aiops.knowledge;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
/** Aggregates ranked Chunk hits into document/version results without losing citations. */
final class KnowledgeSearchResultAssembler {
    private KnowledgeSearchResultAssembler() {}
    static List<Map<String,Object>> toDocuments(List<KnowledgeSearchHit> hits, int topK) {
        Map<String,DocumentAccumulator> grouped = new LinkedHashMap<>();
        int sequence = 0;
        for (KnowledgeSearchHit hit : hits) {
            String key = hit.documentId() + ":" + hit.documentVersion();
            DocumentAccumulator document = grouped.computeIfAbsent(key, ignored -> new DocumentAccumulator(hit));
            document.add(hit, "K" + (++sequence));
        }
        return grouped.values().stream().limit(topK).map(DocumentAccumulator::toMap).toList();
    }
    private static final class DocumentAccumulator {
        private final KnowledgeSearchHit representative;
        private final LinkedHashSet<String> sections = new LinkedHashSet<>();
        private final List<Map<String,Object>> citations = new ArrayList<>();
        private double score;
        private DocumentAccumulator(KnowledgeSearchHit first) {
            representative = first;
            score = first.score();
        }
        private void add(KnowledgeSearchHit hit, String citationId) {
            score = Math.max(score, hit.score());
            if (hit.sectionPath() != null && !hit.sectionPath().isBlank()) sections.add(hit.sectionPath());
            citations.add(Map.of("citationId", citationId, "chunkId", hit.chunkId(),
                    "sectionPath", hit.sectionPath() == null ? "" : hit.sectionPath(),
                    "excerpt", hit.content(), "score", hit.score()));
        }
        private Map<String,Object> toMap() {
            Map<String,Object> result = new LinkedHashMap<>();
            result.put("title", representative.title());
            result.put("sourceUri", representative.sourceUri());
            result.put("documentId", representative.documentId());
            result.put("documentVersion", representative.documentVersion());
            result.put("score", score);
            result.put("matchedSections", List.copyOf(sections));
            result.put("citations", List.copyOf(citations));
            return result;
        }
    }
}
