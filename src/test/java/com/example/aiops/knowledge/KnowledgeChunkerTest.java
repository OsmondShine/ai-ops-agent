package com.example.aiops.knowledge;
import static org.assertj.core.api.Assertions.assertThat;
import org.junit.jupiter.api.Test;
class KnowledgeChunkerTest {
    private final KnowledgeChunker chunker = new KnowledgeChunker();
    @Test
    void preservesHeadingPathAndProducesStableHashes() {
        var chunks = chunker.chunk("# JVM\n\n## Heap\n\nHeap usage reached 95 percent.", 500, 50);
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).sectionPath()).isEqualTo("JVM / Heap");
        assertThat(chunks.get(0).content()).contains("Heap usage");
        assertThat(chunks.get(0).contentHash()).hasSize(64);
    }
    @Test
    void splitsLargeParagraphsWithinConfiguredBoundAndOverlaps() {
        String text = "A".repeat(700) + "\n" + "B".repeat(700);
        var chunks = chunker.chunk(text, 300, 40);
        assertThat(chunks).hasSizeGreaterThan(2);
        assertThat(chunks).allSatisfy(chunk -> assertThat(chunk.content().length()).isLessThanOrEqualTo(300));
        assertThat(chunks).extracting(KnowledgeChunker.Chunk::number).containsSubsequence(0, 1, 2);
    }
    @Test
    void doesNotTreatCodeFenceHeadingsAsDocumentHeadings() {
        String fence = String.valueOf((char) 96).repeat(3);
        String text = "# Runbook\n\n" + fence + "yaml\n# this is data\nkey: value\n" + fence + "\n";
        var chunks = chunker.chunk(text, 500, 50);
        assertThat(chunks).hasSize(1);
        assertThat(chunks.get(0).sectionPath()).isEqualTo("Runbook");
        assertThat(chunks.get(0).content()).contains("# this is data");
    }
}
