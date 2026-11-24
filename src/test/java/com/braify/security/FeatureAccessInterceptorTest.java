package com.braify.security;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class FeatureAccessInterceptorTest {

    private static java.util.Set<String> features(String method, String path) {
        FeatureAccessInterceptor.Rule r = FeatureAccessInterceptor.match(method, path);
        return r == null ? null : r.anyOf();
    }

    @Test
    void templateReadsAreSharedWithESignAndEmail() {
        assertThat(features("GET", "/api/templates")).containsExactlyInAnyOrder("PDF_TEMPLATES", "E_SIGN", "EMAIL_TEMPLATES");
        assertThat(features("GET", "/api/templates/abc")).contains("E_SIGN");
        assertThat(features("POST", "/api/generate-pdf")).contains("E_SIGN");
        assertThat(features("POST", "/api/preview-pdf")).contains("EMAIL_TEMPLATES");
    }

    @Test
    void templateWritesNeedPdfTemplates() {
        assertThat(features("POST", "/api/templates")).containsExactly("PDF_TEMPLATES");
        assertThat(features("PUT", "/api/templates/abc")).containsExactly("PDF_TEMPLATES");
        assertThat(features("GET", "/api/templates/abc/versions")).containsExactly("PDF_TEMPLATES");
        assertThat(features("POST", "/api/pdf/bulk-jobs")).containsExactly("PDF_TEMPLATES");
    }

    @Test
    void emailAndESignAndFiles() {
        assertThat(features("GET", "/api/email-templates")).containsExactlyInAnyOrder("EMAIL_TEMPLATES", "E_SIGN");
        assertThat(features("POST", "/api/email-templates/x/send")).containsExactly("EMAIL_TEMPLATES");
        assertThat(features("GET", "/api/bulk-email/jobs")).containsExactly("EMAIL_TEMPLATES");
        assertThat(features("POST", "/api/esign/documents")).containsExactly("E_SIGN");
        assertThat(features("GET", "/api/esign/contacts")).containsExactlyInAnyOrder("E_SIGN", "EMAIL_TEMPLATES");
        assertThat(features("PUT", "/api/organizations/o1/esign-reminder-policy")).containsExactly("E_SIGN");
        assertThat(features("GET", "/api/organizations/o1/files")).containsExactly("FILE_STORAGE");
        assertThat(features("POST", "/api/organizations/o1/files/upload")).containsExactly("FILE_STORAGE");
    }

    @Test
    void publicAndUngatedPathsHaveNoRule() {
        assertThat(features("GET", "/api/esign/sign/tok")).isNull();
        assertThat(features("GET", "/api/esign/view/tok")).isNull();
        assertThat(features("GET", "/api/dashboard/stats")).isNull();
        assertThat(features("GET", "/api/organizations/o1/branding")).isNull();
        assertThat(features("GET", "/api/storage/f1/url")).isNull();
    }
}
