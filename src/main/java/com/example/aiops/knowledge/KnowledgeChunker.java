package com.example.aiops.knowledge;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.springframework.stereotype.Component;
@Component
public class KnowledgeChunker {
    public List<Chunk> chunk(String markdown, int maxCharacters, int overlap) {
        if (markdown == null || markdown.isBlank()) return List.of();
        if (maxCharacters < 200 || overlap < 0 || overlap >= maxCharacters)
            throw new IllegalArgumentException("Invalid chunking configuration");
        List<Chunk> result = new ArrayList<>();
        List<String> headings = new ArrayList<>();
        StringBuilder section = new StringBuilder();
        StringBuilder block = new StringBuilder();
        boolean fenced = false;
        String backticks = String.valueOf((char) 96).repeat(3);
        for (String line : markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1)) {
            String trimmed = line.stripLeading();
            if (trimmed.startsWith(backticks) || trimmed.startsWith("~~~")) fenced = !fenced;
            boolean headingLine = false;
            if (!fenced && trimmed.startsWith("#")) {
                int level = 0;
                while (level < trimmed.length() && trimmed.charAt(level) == '#') level++;
                if (level > 0 && level <= 6 && level < trimmed.length() && Character.isWhitespace(trimmed.charAt(level))) {
                    flushBlock(block, section, result, maxCharacters, overlap);
                    while (headings.size() >= level) headings.remove(headings.size() - 1);
                    headings.add(trimmed.substring(level).trim());
                    section.setLength(0);
                    section.append(String.join(" / ", headings));
                    headingLine = true;
                }
            }
            if (headingLine) continue;
            if (line.isBlank() && !fenced) flushBlock(block, section, result, maxCharacters, overlap);
            else {
                if (!block.isEmpty()) block.append('\n');
                block.append(line);
                if (block.length() >= maxCharacters) flushBlock(block, section, result, maxCharacters, overlap);
            }
        }
        flushBlock(block, section, result, maxCharacters, overlap);
        List<Chunk> numbered = new ArrayList<>(result.size());
        for (int i = 0; i < result.size(); i++) {
            Chunk item = result.get(i);
            numbered.add(new Chunk(i, item.sectionPath(), item.content(), sha256(item.content())));
        }
        return List.copyOf(numbered);
    }
    private void flushBlock(StringBuilder block, StringBuilder section, List<Chunk> result, int maxCharacters, int overlap) {
        if (block.length() == 0) return;
        String value = block.toString().trim();
        block.setLength(0);
        if (value.isBlank()) return;
        if (value.length() <= maxCharacters) {
            result.add(new Chunk(result.size(), section.toString(), value, sha256(value)));
            return;
        }
        int start = 0;
        while (start < value.length()) {
            int end = Math.min(value.length(), start + maxCharacters);
            if (end < value.length()) {
                int boundary = value.lastIndexOf('\n', end);
                if (boundary > start + maxCharacters / 2) end = boundary;
            }
            String part = value.substring(start, end).trim();
            if (!part.isBlank()) result.add(new Chunk(result.size(), section.toString(), part, sha256(part)));
            if (end >= value.length()) break;
            start = Math.max(start + 1, end - overlap);
        }
    }
    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) { throw new IllegalStateException("SHA-256 unavailable", ex); }
    }
    public record Chunk(int number, String sectionPath, String content, String contentHash) {}
}
