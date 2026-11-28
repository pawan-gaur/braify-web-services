package com.braify.feature.webhook.service;

import com.braify.config.EncryptionService;
import com.braify.feature.webhook.model.WebhookEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class WebhookSignatureTest {

    @Test
    void hmacMatchesKnownVector() {
        // RFC 4231 test case 2
        assertThat(WebhookService.hmacHex("Jefe", "what do ya want for nothing?"))
                .isEqualTo("5bdcc146bf60754e6a042426089575c75a003f089d2739839dec58b964ec3843");
    }

    private static WebhookService serviceWithPlainSecrets() {
        WebhookService svc = mock(WebhookService.class, CALLS_REAL_METHODS);
        EncryptionService enc = mock(EncryptionService.class);
        when(enc.decryptSafe(anyString())).thenAnswer(i -> i.getArgument(0));   // "encrypted" = plain in this test
        ReflectionTestUtils.setField(svc, "encryptionService", enc);
        return svc;
    }

    @Test
    void singleSignatureWithoutRotation() {
        WebhookEndpoint ep = WebhookEndpoint.builder().secretEncrypted("new").build();
        String h = serviceWithPlainSecrets().signatureHeader(ep, "100", "{}");
        assertThat(h).isEqualTo("t=100,v1=" + WebhookService.hmacHex("new", "100.{}"));
    }

    @Test
    void bothSignaturesDuringRotationOverlap() {
        WebhookEndpoint ep = WebhookEndpoint.builder().secretEncrypted("new")
                .previousSecretEncrypted("old").previousSecretExpiresAt(LocalDateTime.now().plusHours(1)).build();
        String h = serviceWithPlainSecrets().signatureHeader(ep, "100", "{}");
        assertThat(h).isEqualTo("t=100,v1=" + WebhookService.hmacHex("new", "100.{}")
                + ",v1=" + WebhookService.hmacHex("old", "100.{}"));
    }

    @Test
    void previousSecretDropsAfterOverlap() {
        WebhookEndpoint ep = WebhookEndpoint.builder().secretEncrypted("new")
                .previousSecretEncrypted("old").previousSecretExpiresAt(LocalDateTime.now().minusMinutes(1)).build();
        assertThat(serviceWithPlainSecrets().signatureHeader(ep, "100", "{}")).doesNotContain(WebhookService.hmacHex("old", "100.{}"));
    }
}
