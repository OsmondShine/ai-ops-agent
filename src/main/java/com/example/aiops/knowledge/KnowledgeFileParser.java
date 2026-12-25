package com.example.aiops.knowledge;

import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.apache.tika.exception.TikaException;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.metadata.TikaCoreProperties;
import org.apache.tika.parser.AutoDetectParser;
import org.apache.tika.sax.BodyContentHandler;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;
import org.xml.sax.SAXException;

/**
 * Extracts bounded plain text from supported knowledge document formats.
 * The MultipartFile stream is consumed directly; file bytes are never copied
 * into an additional byte array.
 */
@Component
public class KnowledgeFileParser {
    private static final int BUFFER_SIZE = 8192;

    public ParsedDocument parse(MultipartFile file, int maxCharacters, long maxBytes) {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("Upload file is empty");
        }
        if (file.getSize() > maxBytes) {
            throw new IllegalArgumentException("Uploaded file exceeds the configured size limit");
        }
        String filename = safeFilename(file.getOriginalFilename());
        String extension = extension(filename);
        if (!("md".equals(extension) || "markdown".equals(extension)
                || "doc".equals(extension) || "docx".equals(extension) || "pdf".equals(extension))) {
            throw new IllegalArgumentException("Only Markdown, DOCX and PDF files are supported");
        }
        if (maxCharacters < 1) {
            throw new IllegalArgumentException("Invalid document character limit");
        }
        try (InputStream input = file.getInputStream()) {
            String text;
            if ("md".equals(extension) || "markdown".equals(extension)) {
                text = readMarkdown(input, maxCharacters);
            } else {
                Metadata metadata = new Metadata();
                metadata.set(TikaCoreProperties.RESOURCE_NAME_KEY, filename);
                BodyContentHandler handler = new BodyContentHandler(maxCharacters);
                new AutoDetectParser().parse(input, handler, metadata);
                text = handler.toString();
            }
            if (text == null || text.isBlank()) {
                throw new IllegalArgumentException("No extractable text found in uploaded document");
            }
            return new ParsedDocument(filename, extension.toUpperCase(Locale.ROOT), text.trim());
        } catch (IllegalArgumentException ex) {
            throw ex;
        } catch (SAXException ex) {
            throw new IllegalArgumentException("Extracted document text exceeds the configured character limit", ex);
        } catch (TikaException ex) {
            throw new IllegalArgumentException("Could not parse uploaded document", ex);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Could not read uploaded document", ex);
        }
    }

    private String readMarkdown(InputStream input, int maxCharacters) throws Exception {
        StringBuilder content = new StringBuilder(Math.min(maxCharacters, 16 * 1024));
        char[] buffer = new char[BUFFER_SIZE];
        try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
            int read;
            while ((read = reader.read(buffer)) != -1) {
                if (content.length() + read > maxCharacters) {
                    throw new IllegalArgumentException("Extracted document text exceeds the configured character limit");
                }
                content.append(buffer, 0, read);
            }
        }
        return content.toString();
    }

    private String safeFilename(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Original filename is required");
        }
        String normalized = value.replace('\\', '/');
        String filename = normalized.substring(normalized.lastIndexOf('/') + 1);
        if (filename.isBlank() || filename.length() > 255) {
            throw new IllegalArgumentException("Invalid uploaded filename");
        }
        return filename;
    }

    private String extension(String filename) {
        int dot = filename.lastIndexOf('.');
        if (dot < 0 || dot == filename.length() - 1) {
            throw new IllegalArgumentException("Uploaded filename must have a supported extension");
        }
        return filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    public record ParsedDocument(String filename, String format, String content) {}
}
