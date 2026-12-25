package com.example.aiops.knowledge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class KnowledgeControllerTest {

    @Test
    void preservesProvidedExternalKey() {
        assertEquals("gateway-runbook-001", KnowledgeController.resolveExternalKey(" gateway-runbook-001 "));
    }

    @Test
    void generatesUniqueExternalKeyWhenMissingOrBlank() {
        String first = KnowledgeController.resolveExternalKey(null);
        String second = KnowledgeController.resolveExternalKey("  ");

        assertNotEquals(first, second);
        assertEquals(43, first.length());
        assertEquals(43, second.length());
        assertTrue(first.startsWith("upload-"));
    }

    @Test
    void rejectsExternalKeyLongerThan128Characters() {
        assertThrows(IllegalArgumentException.class,
                () -> KnowledgeController.resolveExternalKey("x".repeat(129)));
    }
}
