package com.braify.feature.pdf.service;

import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import com.openhtmltopdf.svgsupport.BatikSVGDrawer;
import com.openhtmltopdf.extend.FSStream;
import com.openhtmltopdf.extend.FSStreamFactory;
import com.braify.feature.branding.model.OrgBranding;
import com.braify.feature.quota.service.QuotaService;
import com.braify.feature.pdf.model.Template;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Pattern;

@Slf4j
@Service
@RequiredArgsConstructor
public class PdfGenerationService {

    private final PlaceholderService placeholderService;
    private final QuotaService       quotaService;
    private final com.braify.feature.placeholder.service.GlobalPlaceholderService globalPlaceholderService;
    private final com.braify.feature.storage.service.StorageService storageService;

    // Timeouts for fetching remote resources (images / CSS) during rendering.
    private static final int RESOURCE_CONNECT_TIMEOUT_MS = 4000;
    private static final int RESOURCE_READ_TIMEOUT_MS    = 6000;

    /** Hosts allowed even when internal (the app itself — e.g. the org logo URL in dev). */
    @org.springframework.beans.factory.annotation.Value("${app.base-url:}")
    private String appBaseUrl;
    @org.springframework.beans.factory.annotation.Value("${app.frontend-url:}")
    private String appFrontendUrl;
    /** Extra trusted hosts, comma-separated (e.g. an internal CDN). */
    @org.springframework.beans.factory.annotation.Value("${app.pdf.trusted-resource-hosts:}")
    private String extraTrustedHosts;

    private static final int MAX_REDIRECTS = 3;

    /**
     * Timeout-bounded, fail-soft, SSRF-guarded stream factory for http(s) resources.
     *
     * <p>Timeouts: openhtmltopdf's default opens every remote {@code <img src="http…">} with the
     * JVM-global (effectively infinite) timeout, so one slow host could block the whole render.
     * Each fetch is capped and returns {@code null} on failure, so the resource is skipped.
     *
     * <p>SSRF: template HTML is user-authored, so a resource URL must resolve to a public address —
     * loopback, private, link-local (incl. cloud metadata 169.254.169.254), CGNAT and multicast
     * targets are refused, and redirects are followed manually with the same check on every hop.
     * The app's own host is trusted so its public logo endpoint keeps working in every environment.
     */
    private FSStreamFactory guardedStreamFactory() {
        java.util.Set<String> trusted = trustedHosts();
        return (String uri) -> new FSStream() {
            private InputStream open() {
                try {
                    return fetchGuarded(uri, trusted);
                } catch (Exception e) {
                    log.warn("PDF resource fetch refused/failed, skipping {}: {}", uri, e.getMessage());
                    return null;
                }
            }
            @Override public InputStream getStream() { return open(); }
            @Override public Reader getReader() {
                InputStream is = open();
                return is == null ? null : new InputStreamReader(is, StandardCharsets.UTF_8);
            }
        };
    }

    /** {@code /api/public/files/<uuid>} — relative, or absolute on any host. */
    private static final java.util.regex.Pattern STORED_FILE_URL = java.util.regex.Pattern.compile(
            "(?:https?://[^\\s\"'()<>]+)?/api/public/files/([0-9a-fA-F-]{36})");

    /**
     * Replaces links to public stored files (template images uploaded in the builder) with inline
     * data URIs read straight from storage. The renderer has no base URI for relative links, and this
     * avoids an HTTP round-trip to ourselves; the bytes live only in this render's memory.
     * A file that can't be read is left as-is (the renderer then skips it).
     */
    private String inlineStoredImages(String html) {
        if (html == null || !html.contains("/api/public/files/")) return html;
        java.util.Map<String, String> cache = new java.util.HashMap<>();
        java.util.regex.Matcher m = STORED_FILE_URL.matcher(html);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String dataUri = cache.computeIfAbsent(m.group(1), id -> {
                try {
                    com.braify.feature.storage.model.StoredFile f = storageService.get(id);
                    if (!f.getPurpose().publicRead()) return null;
                    return "data:" + f.getContentType() + ";base64,"
                            + java.util.Base64.getEncoder().encodeToString(storageService.read(f));
                } catch (RuntimeException e) {
                    log.warn("Stored image {} not inlined: {}", id, e.getMessage());
                    return null;
                }
            });
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(dataUri != null ? dataUri : m.group()));
        }
        m.appendTail(out);
        return out.toString();
    }

    /**
     * Every resource URL in a template (images, stylesheets, fonts, SVG) passes through here before
     * it is opened. Only {@code http}, {@code https} and {@code data} are let through, and the
     * scheme is lower-cased so {@code HTTP://…} can't slip past the guarded HTTP fetcher (the
     * library looks schemes up case-sensitively and opens unknown ones with a plain
     * {@code URL.openStream()} — no private-address check, no timeout, and {@code FILE://} works).
     * Returning {@code null} vetoes the request.
     */
    static final com.openhtmltopdf.extend.FSUriResolver SAFE_URI_RESOLVER = new com.openhtmltopdf.extend.FSUriResolver() {
        private final com.openhtmltopdf.extend.FSUriResolver base =
                new com.openhtmltopdf.swing.NaiveUserAgent.DefaultUriResolver();

        @Override public String resolveURI(String baseUri, String uri) {
            if (uri == null) return null;
            String resolved = base.resolveURI(baseUri, uri.trim());
            if (resolved == null) return null;
            int colon = resolved.indexOf(':');
            if (colon <= 0) return null;
            String scheme = resolved.substring(0, colon).toLowerCase(java.util.Locale.ROOT);
            if (!scheme.equals("http") && !scheme.equals("https") && !scheme.equals("data")) {
                log.warn("PDF resource with blocked protocol skipped: {}", scheme);
                return null;
            }
            return scheme + resolved.substring(colon);
        }
    };

    /** Refuses every non-http(s) protocol (file:, jar:, ftp: …) — local files must never be read. */
    private static final FSStreamFactory BLOCKED_STREAM_FACTORY = (String uri) -> new FSStream() {
        @Override public InputStream getStream() {
            log.warn("PDF resource with blocked protocol skipped: {}", uri);
            return null;
        }
        @Override public Reader getReader() { return null; }
    };

    private static InputStream fetchGuarded(String uri, java.util.Set<String> trusted) throws Exception {
        String current = uri;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL url = new URL(current);
            assertPublicTarget(url, trusted);
            java.net.HttpURLConnection conn = (java.net.HttpURLConnection) url.openConnection();
            conn.setInstanceFollowRedirects(false);   // each hop is re-checked below
            conn.setConnectTimeout(RESOURCE_CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(RESOURCE_READ_TIMEOUT_MS);
            int code = conn.getResponseCode();
            if (code >= 300 && code < 400 && conn.getHeaderField("Location") != null) {
                current = new URL(url, conn.getHeaderField("Location")).toString();
                conn.disconnect();
                continue;
            }
            return conn.getInputStream();
        }
        throw new java.io.IOException("Too many redirects");
    }

    private static void assertPublicTarget(URL url, java.util.Set<String> trusted) throws Exception {
        String protocol = url.getProtocol();
        if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new SecurityException("protocol not allowed: " + protocol);
        }
        String host = url.getHost() == null ? "" : url.getHost().toLowerCase();
        if (host.isEmpty()) throw new SecurityException("missing host");
        int port = url.getPort() != -1 ? url.getPort() : url.getDefaultPort();
        if (trusted.contains(host + ":" + port)) return;
        for (java.net.InetAddress addr : java.net.InetAddress.getAllByName(host)) {
            if (isInternal(addr)) throw new SecurityException("internal address not allowed: " + host);
        }
    }

    static boolean isInternal(java.net.InetAddress a) {
        return com.braify.config.infra.net.OutboundTargetGuard.isInternal(a);
    }


    private java.util.Set<String> trustedHosts() {
        java.util.Set<String> hosts = new java.util.HashSet<>();
        for (String u : new String[]{ appBaseUrl, appFrontendUrl }) {
            try {
                if (u != null && !u.isBlank() && new URL(u).getHost() != null) {
                    URL url = new URL(u);
                    int port = url.getPort() != -1 ? url.getPort() : url.getDefaultPort();
                    hosts.add(url.getHost().toLowerCase() + ":" + port);   // host AND port
                }
            } catch (Exception ignored) { /* malformed config — not trusted */ }
        }
        if (extraTrustedHosts != null) {
            // Entries are "host" (https, 443) or "host:port".
            for (String h : extraTrustedHosts.split(",")) {
                if (h.isBlank()) continue;
                String e = h.trim().toLowerCase();
                hosts.add(e.contains(":") ? e : e + ":443");
            }
        }
        return hosts;
    }

    // ── Public API ────────────────────────────────────────────────────────────

    /**
     * Generates a PDF for the given template with data substitution.
     * Enforces the org's monthly document quota before rendering.
     *
     * @param template the PDF template (must include organizationId)
     * @param data     placeholder substitution map
     * @param branding optional org branding (logo, colour, footer); null = no branding
     */
    public byte[] generate(Template template, Map<String, Object> data, OrgBranding branding) throws Exception {
        return generate(template, data, branding, template.getOrganizationId());
    }

    /** As {@link #generate(Template, Map, OrgBranding)}, charging {@code chargeOrgId}'s quota (shared templates). */
    public byte[] generate(Template template, Map<String, Object> data, OrgBranding branding, String chargeOrgId) throws Exception {
        // Enforce monthly document quota
        quotaService.checkAndIncrementDocs(chargeOrgId);
        return render(template, data, branding, chargeOrgId);
    }

    /**
     * Same rendering as {@link #generate} but NOT counted as a generated document: builder previews,
     * and e-sign documents rendered from a template (those count once, as an e-sign send).
     */
    public byte[] preview(Template template, Map<String, Object> data, OrgBranding branding) throws Exception {
        return render(template, data, branding, template.getOrganizationId());
    }

    /**
     * The builder / Generate-page preview: free, but stamped "PREVIEW" on every page so it can't
     * stand in for a generated document (it bypassed the monthly document quota). Globals come from
     * {@code viewerOrgId} — the org previewing, which for a shared template isn't the owner.
     */
    public byte[] previewWatermarked(Template template, Map<String, Object> data, OrgBranding branding,
                                     String viewerOrgId) throws Exception {
        return watermark(render(template, data, branding, viewerOrgId), "PREVIEW");
    }

    /**
     * @param globalsOrgId whose global placeholders fill the gaps — the org generating the
     *                     document (for a shared template that's the receiver, not the owner)
     */
    private byte[] render(Template template, Map<String, Object> data, OrgBranding branding,
                          String globalsOrgId) throws Exception {

        // Layer org-level global placeholders under the caller-supplied data
        // (explicit non-blank values win; globals fill everything else).
        Map<String, Object> merged = globalPlaceholderService.mergeForOrg(
                globalsOrgId != null ? globalsOrgId : template.getOrganizationId(), data);
        String rawTemplate = template.getHtmlContent();
        String html        = inlineStoredImages(placeholderService.replacePlaceholders(rawTemplate, merged));

        log.debug("Generating PDF for template: {} (standalone={})",
                template.getId(), isFullHtmlDocument(rawTemplate));

        try (ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            PdfRendererBuilder builder = new PdfRendererBuilder();
            builder.useFastMode();
            // Bound remote image/CSS fetches so a slow host can't hang the render.
            builder.useHttpStreamImplementation(guardedStreamFactory());
            builder.useProtocolsStreamImplementation(BLOCKED_STREAM_FACTORY, "file", "jar", "ftp");
            // The two lines above are matched by exact, case-sensitive scheme; anything they
            // don't list is opened directly by the library. This resolver is the actual gate.
            builder.useUriResolver(SAFE_URI_RESOLVER);
            builder.useSVGDrawer(new BatikSVGDrawer());

            if (isFullHtmlDocument(rawTemplate)) {
                // The template IS a complete HTML document (e.g. an uploaded design with its own
                // <head>/<style>/@page). Render it verbatim so its own styling and page setup are
                // honored — do NOT flatten it into a body fragment or wrap it in the system chrome.
                // Parse with jsoup's lenient HTML parser and hand openhtmltopdf a W3C DOM, which
                // preserves the <style> CSS intact (no XML re-serialization / escaping of selectors).
                org.jsoup.nodes.Document jsoup = Jsoup.parse(html);
                scrubOfficeJunk(jsoup);
                org.w3c.dom.Document w3c = new org.jsoup.helper.W3CDom().fromJsoup(jsoup);
                builder.withW3cDocument(w3c, null);
            } else {
                // Legacy path: template stores a body fragment (+ separate cssContent); wrap it in
                // the system document shell and apply org branding (logo / footer / brand colour).
                String cleaned  = sanitizeHtml(html);
                // Inline again: the template's separate cssContent (background images) is added here.
                String fullHtml = inlineStoredImages(buildHtmlDocument(cleaned, template, branding));
                builder.withHtmlContent(fullHtml, null);
            }

            builder.toStream(baos);
            builder.run();
            return baos.toByteArray();
        }
    }

    /**
     * True when the template content is a self-contained HTML document (has a doctype, an
     * {@code <html>} root, or a {@code <head>}/{@code <style>} block) rather than the body-only
     * fragment the builder normally produces. Such documents carry their own styling and page
     * setup and must be rendered verbatim.
     */
    private static boolean isFullHtmlDocument(String html) {
        if (html == null) return false;
        String head = html.stripLeading();
        String lower = head.length() > 4000 ? head.substring(0, 4000).toLowerCase() : head.toLowerCase();
        return lower.startsWith("<!doctype")
                || lower.contains("<html")
                || lower.contains("<head")
                || lower.contains("<style");
    }

    /**
     * Backward-compatible overload — no branding applied.
     * Used by preview endpoints and any caller that hasn't migrated yet.
     */
    public byte[] generate(Template template, Map<String, Object> data) throws Exception {
        return generate(template, data, null);
    }

    // ── HTML document builder ─────────────────────────────────────────────────

    private String buildHtmlDocument(String bodyHtml, Template template, OrgBranding branding) {
        String css         = template.getCssContent() != null ? template.getCssContent() : "";
        String pageSize    = template.getPageSize() != null ? template.getPageSize() : "A4";
        String orientation = "landscape".equalsIgnoreCase(template.getOrientation()) ? " landscape" : "";

        int mt = template.getMarginTop()    != null ? template.getMarginTop()    : 20;
        int mb = template.getMarginBottom() != null ? template.getMarginBottom() : 20;
        int ml = template.getMarginLeft()   != null ? template.getMarginLeft()   : 15;
        int mr = template.getMarginRight()  != null ? template.getMarginRight()  : 15;

        // ── Branding extras ──────────────────────────────────────────────────
        String brandColorVar = "";
        String headerHtml    = "";
        String footerHtml    = "";

        if (branding != null) {
            if (branding.getPrimaryColor() != null && !branding.getPrimaryColor().isBlank()) {
                brandColorVar = "--brand-color: " + branding.getPrimaryColor() + ";";
            }
            // Prefer the hosted logo URL (works after cloud offload); fall back to inline base64.
            String pdfLogo = (branding.getLogoUrl() != null && !branding.getLogoUrl().isBlank())
                    ? branding.getLogoUrl()
                    : branding.getLogoBase64();
            if (pdfLogo != null && !pdfLogo.isBlank()) {
                headerHtml = """
                        <div style="text-align:left;margin-bottom:12px;">
                          <img src="%s" alt="Logo" style="max-height:48px;max-width:200px;"/>
                        </div>
                        """.formatted(pdfLogo);
            }
            if (branding.getFooterText() != null && !branding.getFooterText().isBlank()) {
                footerHtml = """
                        <div style="margin-top:24px;padding-top:8px;border-top:1px solid #e5e7eb;
                                    font-size:9px;color:#9ca3af;">
                          %s
                        </div>
                        """.formatted(escapeHtml(branding.getFooterText()));
            }
        }

        return """
                <!DOCTYPE html>
                <html>
                <head>
                <meta charset="UTF-8"/>
                <style>
                :root { %s }
                @page {
                  size: %s%s;
                  margin: %dmm %dmm %dmm %dmm;
                }
                * { box-sizing: border-box; }
                body {
                  font-family: Arial, Helvetica, sans-serif;
                  font-size: 12px;
                  margin: 0;
                  padding: 0;
                  position: relative;
                }
                table { border-collapse: collapse; width: 100%%; }
                th, td { border: 1px solid #ddd; padding: 6px 10px; }
                th { background-color: #f2f2f2; font-weight: bold; }
                img { display: inline-block; }
                .dynamic-field { color: inherit; }
                %s
                </style>
                </head>
                <body>
                %s
                %s
                %s
                </body>
                </html>
                """.formatted(
                brandColorVar,
                pageSize, orientation, mt, mr, mb, ml,
                css,
                headerHtml,
                bodyHtml,
                footerHtml);
    }

    // ── HTML sanitiser ────────────────────────────────────────────────────────

    /**
     * Strips Microsoft Office / Word-specific markup that breaks openhtmltopdf's
     * XML parser.  Typical culprits are content pasted from Word into the builder:
     *
     *  • Namespace-prefixed elements: &lt;o:p&gt;, &lt;w:*&gt;, &lt;m:*&gt;, &lt;v:*&gt;, &lt;st1:*&gt;
     *  • xmlns:* attributes that declare Office namespaces on HTML elements
     *  • mso-* CSS properties inside style attributes
     *  • XML processing instructions (&lt;?xml …?&gt;)
     *  • IE conditional comments (&lt;!--[if …]&gt; … &lt;![endif]--&gt;)
     */
    private static final Pattern MSO_STYLE_PROP =
            Pattern.compile("(?i)\\s*mso-[^;\"']*(?:;|(?=[\"']))", Pattern.DOTALL);
    private static final Pattern PANOSE_PROP =
            Pattern.compile("(?i)\\s*panose-[^;\"']*(?:;|(?=[\"']))", Pattern.DOTALL);

    private static String sanitizeHtml(String html) {
        if (html == null || html.isBlank()) return html;

        // 1. Strip XML processing instructions and IE conditional comments first
        //    (Jsoup won't parse these well, so handle with regex before parsing)
        String s = html
                .replaceAll("(?s)<\\?xml[^>]*\\?>", "")
                .replaceAll("(?s)<!--\\[if[^]]*]>.*?<!\\[endif]-->", "")
                .replaceAll("(?s)<!--\\[if[^]]*]>.*?<![\\s\\S]*?-->", "");

        // 2. Parse as HTML fragment with Jsoup (lenient parser handles malformed markup)
        Document doc = Jsoup.parseBodyFragment(s);
        doc.outputSettings()
           .syntax(Document.OutputSettings.Syntax.xml)   // emit XHTML for openhtmltopdf
           .charset(java.nio.charset.StandardCharsets.UTF_8)
           .prettyPrint(false);

        // 3-5. Strip Office/Word junk (namespaced elements, xmlns decls, mso-*/panose-* props)
        scrubOfficeJunk(doc);

        // 6. Return just the cleaned body inner HTML
        return doc.body().html();
    }

    /**
     * Removes Microsoft Office / Word artefacts from a parsed document, in place:
     * namespace-prefixed elements ({@code <o:p>}, {@code <w:*>}, …), {@code xmlns:*} attribute
     * declarations, and {@code mso-*}/{@code panose-*} inline-style properties. Shared by the
     * body-fragment path and the full-document path.
     */
    private static void scrubOfficeJunk(Document doc) {
        // Remove elements whose tag name contains a colon (namespace-prefixed), keeping their text.
        for (Element el : doc.select("*")) {
            if (el.tagName().contains(":")) el.unwrap();
        }
        // Strip Office XML namespace declarations from every element's attributes.
        for (Element el : doc.getAllElements()) {
            el.attributes().asList().stream()
              .filter(a -> a.getKey().startsWith("xmlns:") ||
                           a.getKey().equalsIgnoreCase("xmlns"))
              .map(org.jsoup.nodes.Attribute::getKey)
              .toList()
              .forEach(el::removeAttr);
        }
        // Scrub mso-* and panose-* properties from inline style attributes.
        for (Element el : doc.getAllElements()) {
            String style = el.attr("style");
            if (!style.isBlank()) {
                style = MSO_STYLE_PROP.matcher(style).replaceAll("");
                style = PANOSE_PROP.matcher(style).replaceAll("");
                if (style.isBlank()) el.removeAttr("style");
                else el.attr("style", style.trim());
            }
        }
    }

    private static String escapeHtml(String text) {
        return text.replace("&", "&amp;")
                   .replace("<", "&lt;")
                   .replace(">", "&gt;")
                   .replace("\"", "&quot;");
    }

    /** Large, light diagonal text across every page (stays selectable-proof: drawn as page content). */
    static byte[] watermark(byte[] pdf, String text) throws java.io.IOException {
        try (org.apache.pdfbox.pdmodel.PDDocument doc =
                     org.apache.pdfbox.pdmodel.PDDocument.load(new java.io.ByteArrayInputStream(pdf))) {
            var font = org.apache.pdfbox.pdmodel.font.PDType1Font.HELVETICA_BOLD;
            var gs = new org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState();
            gs.setNonStrokingAlphaConstant(0.12f);
            for (org.apache.pdfbox.pdmodel.PDPage page : doc.getPages()) {
                var box = page.getMediaBox();
                float size = Math.min(box.getWidth(), box.getHeight()) / 5f;
                float width = font.getStringWidth(text) / 1000f * size;
                try (var cs = new org.apache.pdfbox.pdmodel.PDPageContentStream(doc, page,
                        org.apache.pdfbox.pdmodel.PDPageContentStream.AppendMode.APPEND, true, true)) {
                    cs.setGraphicsStateParameters(gs);
                    cs.setNonStrokingColor(0.55f, 0.1f, 0.1f);
                    cs.beginText();
                    cs.setFont(font, size);
                    double angle = Math.atan2(box.getHeight(), box.getWidth());
                    float cx = box.getLowerLeftX() + box.getWidth() / 2f, cy = box.getLowerLeftY() + box.getHeight() / 2f;
                    var m = org.apache.pdfbox.util.Matrix.getRotateInstance(angle, cx, cy);
                    m.translate(-width / 2f, -size / 3f);
                    cs.setTextMatrix(m);
                    cs.showText(text);
                    cs.endText();
                }
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }
}
