package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ESignSmsServiceTest {

    @Test
    void normalizesToE164() {
        assertThat(ESignSmsService.normalizePhone("+250 788-123 456")).isEqualTo("+250788123456");
        assertThat(ESignSmsService.normalizePhone("00 44 (20) 7946 0958")).isEqualTo("+442079460958");
        assertThat(ESignSmsService.normalizePhone("  ")).isNull();
        assertThatThrownBy(() -> ESignSmsService.normalizePhone("0788123456")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void bodyIsPlainAsciiAndShort() {
        ESignDocument doc = ESignDocument.builder().title("Contrat de prêt — révisé “final” " + "x".repeat(80)).build();
        String body = ESignSmsService.body("Société Générale Rwanda Limited Holdings", doc, "https://braify.com/s/AbCdEf1234");
        assertThat(body).matches("\\A\\p{ASCII}*\\z");
        assertThat(body).contains("https://braify.com/s/AbCdEf1234");
        assertThat(body.length()).isLessThanOrEqualTo(160);
    }
}
