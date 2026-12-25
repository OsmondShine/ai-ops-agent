package com.example.aiops.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

class KnowledgeFileParserTest {
    private final KnowledgeFileParser parser = new KnowledgeFileParser();

    @Test
    void parsesMarkdownAsUtf8WithoutCorruptingChineseCharacters() {
        String markdown = "# 网关故障排查\n\n检查后端服务状态。";
        MockMultipartFile file = new MockMultipartFile("file", "gateway.md", "text/markdown",
                markdown.getBytes(StandardCharsets.UTF_8));

        KnowledgeFileParser.ParsedDocument parsed = parser.parse(file, 10_000, 1024 * 1024);

        assertEquals("gateway.md", parsed.filename());
        assertEquals("MD", parsed.format());
        assertEquals(markdown, parsed.content());
    }

    @Test
    void rejectsUnsupportedFileExtensions() {
        MockMultipartFile file = new MockMultipartFile("file", "notes.txt", "text/plain",
                "not supported".getBytes(StandardCharsets.UTF_8));

        assertThrows(IllegalArgumentException.class, () -> parser.parse(file, 10_000, 1024 * 1024));
    }

    @Test
    void rejectsFilesLargerThanConfiguredLimitBeforeParsing() {
        MockMultipartFile file = new MockMultipartFile("file", "large.md", "text/markdown",
                "123456".getBytes(StandardCharsets.UTF_8));

        assertThrows(IllegalArgumentException.class, () -> parser.parse(file, 10_000, 5));
    }

    @Test
    void rejectsMarkdownExceedingExtractedTextLimit() {
        MockMultipartFile file = new MockMultipartFile("file", "large.md", "text/markdown",
                "123456".getBytes(StandardCharsets.UTF_8));

        assertThrows(IllegalArgumentException.class, () -> parser.parse(file, 5, 1024));
    }
}
