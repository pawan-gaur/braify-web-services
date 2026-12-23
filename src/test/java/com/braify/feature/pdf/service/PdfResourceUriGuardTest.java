package com.braify.feature.pdf.service;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class PdfResourceUriGuardTest {

    private static String resolve(String uri) {
        return PdfGenerationService.SAFE_URI_RESOLVER.resolveURI(null, uri);
    }

    @Test
    void httpAndDataPassWithALowerCaseScheme() {
        assertEquals("https://example.com/a.png", resolve("https://example.com/a.png"));
        assertEquals("http://169.254.169.254/latest", resolve("HTTP://169.254.169.254/latest"));   // now reaches the guarded fetcher
        assertEquals("https://example.com/a.png", resolve("HtTpS://example.com/a.png"));
        assertEquals("data:image/png;base64,AAAA", resolve("data:image/png;base64,AAAA"));
    }

    @Test
    void everyOtherSchemeIsVetoed() {
        assertNull(resolve("file:///etc/passwd"));
        assertNull(resolve("FILE:///etc/passwd"));
        assertNull(resolve("Jar:file:/app.jar!/application.yml"));
        assertNull(resolve("ftp://example.com/x"));
        assertNull(resolve("gopher://example.com/x"));
        assertNull(resolve("relative/path.png"));   // no base URI
        assertNull(resolve(null));
    }
}
