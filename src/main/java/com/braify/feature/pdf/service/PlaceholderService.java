package com.braify.feature.pdf.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Slf4j
@Service
public class PlaceholderService {

    /** {@code {{{path}}}} (group 1, inserted as-is) or {@code {{path}}} (group 2, HTML-escaped). */
    private static final Pattern PLACEHOLDER_PATTERN =
            Pattern.compile("\\{\\{\\{([^{}]+)}}}|\\{\\{([^}]+)}}");

    /**
     * Replace all {{path}} placeholders in html with values from data map.
     * Supports: {{name}}, {{user.name}}, {{items[0].price}}
     *
     * <p>Values are text and are HTML-escaped, so data from an API caller, a spreadsheet row or
     * a signer can't add markup (links, images, styles, remote resources) to the document.
     * A template author who wants a value inserted as HTML writes {@code {{{name}}}}.
     */
    public String replacePlaceholders(String html, Map<String, Object> data) {
        if (html == null || data == null) return html;
        log.debug("replacePlaceholders: dataKeys={}", data.keySet());
        StringBuffer result = new StringBuffer();
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(html);
        while (matcher.find()) {
            boolean raw = matcher.group(1) != null;
            String path = (raw ? matcher.group(1) : matcher.group(2)).trim();
            String value = resolvePath(data, path);
            if (!raw && !value.equals("{{" + path + "}}"))   // an unresolved token stays visible as typed
                value = com.braify.config.infra.email.SafeHtml.esc(value);
            // Escape $ and \ so they're not treated as regex group references
            matcher.appendReplacement(result, Matcher.quoteReplacement(value));
        }
        matcher.appendTail(result);
        return result.toString();
    }

    /** Extract placeholder names from HTML (for template metadata) */
    public List<String> extractPlaceholders(String html) {
        List<String> found = new ArrayList<>();
        if (html == null) return found;
        log.debug("extractPlaceholders: scanning HTML for {{...}} tokens");
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(html);
        while (matcher.find()) {
            String path = (matcher.group(1) != null ? matcher.group(1) : matcher.group(2)).trim();
            if (!found.contains(path)) {
                found.add(path);
            }
        }
        log.debug("extractPlaceholders: found {} placeholder(s): {}", found.size(), found);
        return found;
    }

    /**
     * Resolve a dot-notation path against a nested Map.
     * Examples:
     *   "name"              → data.get("name")
     *   "user.name"         → data.get("user").get("name")
     *   "items[0].price"    → data.get("items")[0].get("price")
     */
    @SuppressWarnings("unchecked")
    private String resolvePath(Map<String, Object> data, String path) {
        try {
            String[] segments = path.split("\\.");
            Object current = data;

            for (String segment : segments) {
                if (current == null) return "";

                if (segment.contains("[")) {
                    // array access: items[0]
                    String key = segment.substring(0, segment.indexOf('['));
                    int index = Integer.parseInt(
                            segment.substring(segment.indexOf('[') + 1, segment.indexOf(']')));

                    current = ((Map<String, Object>) current).get(key);
                    if (current instanceof List<?> list) {
                        current = list.get(index);
                    } else {
                        return "";
                    }
                } else {
                    current = ((Map<String, Object>) current).get(segment);
                }
            }
            return current != null ? current.toString() : "";
        } catch (Exception e) {
            return "{{" + path + "}}"; // leave unresolved placeholder visible
        }
    }
}
