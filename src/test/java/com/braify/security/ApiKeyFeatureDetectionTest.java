package com.braify.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ApiKeyFeatureDetectionTest {

    @Test
    void mapsEachExternalAreaToItsFeature() {
        assertEquals("PDF_TEMPLATES",   ApiKeyAuthFilter.detectFeature("/api/external/pdf/generate"));
        assertEquals("EMAIL_TEMPLATES", ApiKeyAuthFilter.detectFeature("/api/external/email/send"));
        assertEquals("E_SIGN",          ApiKeyAuthFilter.detectFeature("/api/external/esign/documents"));
        assertEquals("FILE_STORAGE",    ApiKeyAuthFilter.detectFeature("/api/external/files/org1/upload"));
    }

    @Test
    void anythingElseHasNoFeatureAndIsRefusedByTheFilter() {
        // The raw form of an encoded path must never be what is matched.
        assertNull(ApiKeyAuthFilter.detectFeature("/api/external/%70df/generate"));
        assertNull(ApiKeyAuthFilter.detectFeature("/api/external/pdfx/generate"));
        assertNull(ApiKeyAuthFilter.detectFeature("/api/external/PDF/generate"));
        assertNull(ApiKeyAuthFilter.detectFeature("/api/external/"));
        assertNull(ApiKeyAuthFilter.detectFeature(null));
    }
}
