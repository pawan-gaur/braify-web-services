package com.braify.config.infra.email;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EmailPlaceholderTest {

    @Test
    void fillsKnownTokensAndBlanksMissingOnes() {
        assertThat(EmailDispatcher.replacePlaceholders("Hi {{first_name}}, from {{ company }}{{unknown}}!",
                Map.of("first_name", "Ana", "company", "Acme")))
                .isEqualTo("Hi Ana, from Acme!");
    }

    @Test
    void valuesWithRegexSpecialCharactersAreInsertedLiterally() {
        assertThat(EmailDispatcher.replacePlaceholders("Total: {{amount}}", Map.of("amount", "$1,200 \\\\ $2")))
                .isEqualTo("Total: $1,200 \\\\ $2");
    }

    @Test
    void textWithoutTokensIsUntouched() {
        assertThat(EmailDispatcher.replacePlaceholders("plain { text }", Map.of())).isEqualTo("plain { text }");
    }
}
