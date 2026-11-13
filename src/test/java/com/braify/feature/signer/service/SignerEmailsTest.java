package com.braify.feature.signer.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SignerEmailsTest {

    @Test
    void normalizeTrimsAndLowercasesAsciiOnly() {
        assertThat(SignerEmails.normalize("  Jane.Doe@Example.COM ")).isEqualTo("jane.doe@example.com");
        assertThat(SignerEmails.normalize("   ")).isNull();
        assertThat(SignerEmails.normalize(null)).isNull();
        // Non-ASCII letters are left alone (no Unicode case-folding collisions).
        assertThat(SignerEmails.normalize("ÉLISE@x.com")).isEqualTo("Élise@x.com");
    }

    @Test
    void sameComparesNormalized() {
        assertThat(SignerEmails.same("A@B.com", " a@b.com")).isTrue();
        assertThat(SignerEmails.same("a@b.com", "a@c.com")).isFalse();
        assertThat(SignerEmails.same(null, null)).isFalse();
    }
}
