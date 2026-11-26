package com.aiinterviewer;

import org.junit.jupiter.api.Test;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class TokensTest {

    private Tokens tokens = new Tokens("test-secret-that-is-at-least-32-chars-long");

    @Test
    void issueAndVerify_roundtrip() {
        UUID id = UUID.randomUUID();
        String token = tokens.issue(id);
        assertNotNull(token);
        assertEquals(id, tokens.verify(token));
    }

    @Test
    void verify_tamperedSignature_returnsNull() {
        UUID id = UUID.randomUUID();
        String token = tokens.issue(id);
        String tampered = token.substring(0, token.lastIndexOf('.')) + ".invalidsignature";
        assertNull(tokens.verify(tampered));
    }

    @Test
    void verify_malformed_returnsNull() {
        assertNull(tokens.verify("not.a.valid.jwt.at.all"));
        assertNull(tokens.verify(""));
        assertNull(tokens.verify(null));
    }

    @Test
    void issue_shortSecret_throws() {
        assertThrows(IllegalArgumentException.class, () -> new Tokens("short"));
    }
}
