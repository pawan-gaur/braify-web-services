package com.braify.config.infra.email;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class EmailPlaceholderEscapingTest {

    private static final String ATTACK = "<a href=\"https://evil.example\">Reset your password</a><script>x()</script>";

    @Test
    void valuesAreTextInTheHtmlBody() {
        String out = EmailDispatcher.replacePlaceholders("<p>Hi {{name}}</p>", Map.of("name", ATTACK));
        assertThat(out).doesNotContain("<a ").doesNotContain("<script>")
                .isEqualTo("<p>Hi &lt;a href=&quot;https://evil.example&quot;&gt;Reset your password&lt;/a&gt;&lt;script&gt;x()&lt;/script&gt;</p>");
    }

    @Test
    void linksStillWorkWhenEscaped() {
        assertThat(EmailDispatcher.replacePlaceholders("<a href=\"{{link}}\">Open</a>", Map.of("link", "https://app.example/x?a=1&b=2")))
                .isEqualTo("<a href=\"https://app.example/x?a=1&amp;b=2\">Open</a>");
    }

    @Test
    void ourOwnMarkupAndTripleBracesAreInsertedAsHtml() {
        assertThat(EmailDispatcher.replacePlaceholders("{{brandMark}}", Map.of("brandMark", SafeHtml.of("<img src=\"x\">"))))
                .isEqualTo("<img src=\"x\">");
        assertThat(EmailDispatcher.replacePlaceholders("{{{ signature }}}", Map.of("signature", "<b>Ana</b>")))
                .isEqualTo("<b>Ana</b>");
        assertThat(EmailDispatcher.replacePlaceholders("x{{{missing}}}y", Map.of())).isEqualTo("xy");
    }

    @Test
    void subjectsAndPlainTextAreNeverEscaped() {
        assertThat(EmailDispatcher.replacePlaceholdersPlain("Invoice for {{org}}", Map.of("org", "Smith & Sons <UK>")))
                .isEqualTo("Invoice for Smith & Sons <UK>");
    }
}
