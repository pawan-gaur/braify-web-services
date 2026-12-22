package com.braify.feature.pdf.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class PlaceholderEscapingTest {

    private final PlaceholderService service = new PlaceholderService();

    @Test
    void valuesAreTextByDefault() {
        String out = service.replacePlaceholders("<p>{{name}}</p>",
                Map.of("name", "<img src=\"HTTP://169.254.169.254/x\"> Tom & Co"));
        assertThat(out).isEqualTo("<p>&lt;img src=&quot;HTTP://169.254.169.254/x&quot;&gt; Tom &amp; Co</p>");
    }

    @Test
    void nestedPathsAndPlainValuesStillResolve() {
        assertThat(service.replacePlaceholders("{{user.name}} / {{items[0].price}} / {{missing}}",
                Map.of("user", Map.of("name", "Ana"), "items", List.of(Map.of("price", 12.5)))))
                .isEqualTo("Ana / 12.5 / ");
    }

    @Test
    void tripleBracesInsertHtmlOnPurpose() {
        assertThat(service.replacePlaceholders("<div>{{{ rows }}}</div>", Map.of("rows", "<tr><td>1</td></tr>")))
                .isEqualTo("<div><tr><td>1</td></tr></div>");
    }

    @Test
    void extractionSeesBothForms() {
        assertThat(service.extractPlaceholders("{{a}} {{{ b }}} {{a}}")).containsExactly("a", "b");
    }
}
