package com.braify.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RequestLogRedactionTest {

    @Test
    void linkTokensNeverReachTheLog() {
        assertEquals("/api/esign/sign/***", RequestLoggingFilter.redact("/api/esign/sign/eyJhbGciOi.payload.sig"));
        assertEquals("/api/esign/sign/***/fields/f1", RequestLoggingFilter.redact("/api/esign/sign/eyJ.a.b/fields/f1"));
        assertEquals("/api/esign/view/***/pdf", RequestLoggingFilter.redact("/api/esign/view/eyJ.a.b/pdf"));
        assertEquals("/api/track/c/***", RequestLoggingFilter.redact("/api/track/c/abc.def"));
        assertEquals("/api/s/***", RequestLoggingFilter.redact("/api/s/Ab3dE9"));
    }

    @Test
    void ordinaryPathsAreUntouched() {
        assertEquals("/api/esign/documents/123", RequestLoggingFilter.redact("/api/esign/documents/123"));
        assertEquals("/api/templates", RequestLoggingFilter.redact("/api/templates"));
    }
}
