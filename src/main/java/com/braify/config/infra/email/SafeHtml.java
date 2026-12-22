package com.braify.config.infra.email;

import org.springframework.web.util.HtmlUtils;

/**
 * A placeholder value that is already HTML and must be inserted as-is — markup our own code built
 * (a brand mark, a footer block). Every other placeholder value is treated as text and
 * HTML-escaped when it is put into an email or PDF, so a name, title or any caller-supplied value
 * can never add markup or links to a message.
 *
 * <p>Whoever creates one is responsible for escaping any text inside it — use {@link #esc}.
 * Template authors can opt out per token instead by writing {@code {{{token}}}}.
 */
public record SafeHtml(String html) {

    public static SafeHtml of(String html) {
        return new SafeHtml(html == null ? "" : html);
    }

    /** HTML-escapes text ({@code & < > " '}); null becomes empty. */
    public static String esc(Object text) {
        return text == null ? "" : HtmlUtils.htmlEscape(text.toString(), "UTF-8");
    }

    @Override public String toString() {
        return html;
    }
}
