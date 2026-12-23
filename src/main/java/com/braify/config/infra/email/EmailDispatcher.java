package com.braify.config.infra.email;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Central outbound-email entry point.
 *
 * <p>The provider (Resend / SendGrid / Mailgun / SMTP) and credentials are resolved
 * per-organisation by {@link EmailConfigResolver}: the org's own config, else the
 * platform-admin default, else the built-in Resend credentials from
 * {@code application.yml}. Every public method therefore takes an {@code orgId}
 * (nullable — {@code null} skips the org layer and uses the platform/global default).
 *
 * <p>Overloads that accept an {@code htmlTransform} apply it to the final HTML
 * <em>after</em> placeholder substitution. Bulk email uses this to inject its
 * open-tracking pixel and rewrite links (which may themselves contain placeholders,
 * so the transform must run once the real URLs are resolved). Pass {@code null} for none.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmailDispatcher {

    private static final String DEFAULT_SUBJECT = "Braify Email";

    private final EmailConfigResolver  configResolver;
    private final EmailSenderFactory   senderFactory;
    private final com.braify.feature.emaildomain.service.SendingDomainHealth sendingDomainHealth;

    /**
     * Optional sender address for transactional mail (sign-in codes) — use a different subdomain
     * than bulk/marketing mail so Gmail keeps codes out of Promotions. Blank = resolved address.
     */
    @Value("${resend.transactional-from-email:}")
    private String transactionalFromEmail;

    @Value("${emailDispatcher.template-bucket-url:}")
    private String templateBucketUrl;

    // ── S3-template sends ──────────────────────────────────────────────────────

    public EmailSendResult sendEmail(String orgId, String email, String templateName,
                                     Map<String, Object> placeholders) {
        return sendTemplatedEmail(orgId, email, templateName, DEFAULT_SUBJECT, placeholders, Collections.emptyList());
    }

    public EmailSendResult sendEmail(String orgId, String email, String templateName,
                                     Map<String, Object> placeholders,
                                     byte[] attachmentData, String attachmentFileName) {
        List<OutboundEmail.Attachment> attachments = new ArrayList<>();
        buildAttachment(attachmentFileName, attachmentData).ifPresent(attachments::add);
        return sendTemplatedEmail(orgId, email, templateName, DEFAULT_SUBJECT, placeholders, attachments);
    }

    public EmailSendResult sendMultipleAttachmentEmail(String orgId, String email, String templateName,
                                                       Map<String, Object> placeholders,
                                                       Map<String, byte[]> attachmentsData) {
        List<OutboundEmail.Attachment> attachments = new ArrayList<>();
        if (attachmentsData != null) {
            attachmentsData.forEach((fileName, fileBytes) ->
                    buildAttachment(fileName, fileBytes).ifPresent(attachments::add));
        }
        return sendTemplatedEmail(orgId, email, templateName, DEFAULT_SUBJECT, placeholders, attachments);
    }

    // ── Inline HTML sends ──────────────────────────────────────────────────────

    public EmailSendResult sendHtmlEmail(String orgId, String email, String subject,
                                         String html, Map<String, Object> placeholders) {
        return sendHtmlEmail(orgId, email, subject, html, placeholders, null);
    }

    /**
     * Sends an HTML email with an optional sender display-name override.
     * The address of the resolved config is preserved; only the display name is swapped.
     *
     * @param senderDisplayName display name for the "From:" field (e.g. the org name);
     *                          {@code null} uses the resolved config's own name.
     */
    public EmailSendResult sendHtmlEmail(String orgId, String email, String subject,
                                         String html, Map<String, Object> placeholders,
                                         String senderDisplayName) {
        return sendHtmlEmail(orgId, email, null, subject, html, placeholders, senderDisplayName);
    }

    /** Sends an HTML email with optional CC recipients and a display-name override. */
    public EmailSendResult sendHtmlEmail(String orgId, String email, List<String> ccEmails,
                                         String subject, String html, Map<String, Object> placeholders,
                                         String senderDisplayName) {
        return sendHtmlEmail(orgId, email, ccEmails, subject, html, placeholders, senderDisplayName, null);
    }

    /**
     * Full inline-HTML overload with an optional {@code htmlTransform} applied to the
     * final HTML after placeholder substitution (e.g. bulk-email open-pixel + link rewrite).
     */
    public EmailSendResult sendHtmlEmail(String orgId, String email, List<String> ccEmails,
                                         String subject, String html, Map<String, Object> placeholders,
                                         String senderDisplayName, UnaryOperator<String> htmlTransform) {
        String renderedSubject = replacePlaceholdersPlain(
                isBlank(subject) ? DEFAULT_SUBJECT : subject, safePlaceholders(placeholders));
        String renderedHtml = applyTransform(
                replacePlaceholders(html, safePlaceholders(placeholders)), htmlTransform);
        return send(orgId, email, ccEmails, renderedSubject, renderedHtml, Collections.emptyList(), senderDisplayName);
    }

    // ── Inline HTML sends with attachments ─────────────────────────────────────

    public EmailSendResult sendHtmlEmailWithAttachment(String orgId, String email, String subject,
                                                       String html, Map<String, Object> placeholders,
                                                       byte[] attachmentData, String attachmentFileName) {
        return sendHtmlEmailWithAttachment(orgId, email, subject, html, placeholders,
                attachmentData, attachmentFileName, null);
    }

    public EmailSendResult sendHtmlEmailWithAttachment(String orgId, String email, String subject,
                                                       String html, Map<String, Object> placeholders,
                                                       byte[] attachmentData, String attachmentFileName,
                                                       String senderDisplayName) {
        String renderedSubject = replacePlaceholdersPlain(
                isBlank(subject) ? DEFAULT_SUBJECT : subject, safePlaceholders(placeholders));
        String renderedHtml = replacePlaceholders(html, safePlaceholders(placeholders));

        List<OutboundEmail.Attachment> attachments = new ArrayList<>();
        buildAttachment(attachmentFileName, attachmentData).ifPresent(attachments::add);

        return send(orgId, email, null, renderedSubject, renderedHtml, attachments, senderDisplayName);
    }

    /** Sends an HTML email with multiple binary attachments and optional CC recipients. */
    public EmailSendResult sendHtmlEmailWithAttachments(String orgId, String email, List<String> ccEmails,
                                                        String subject, String html, Map<String, Object> placeholders,
                                                        Map<String, byte[]> attachmentsMap, String senderDisplayName) {
        return sendHtmlEmailWithAttachments(orgId, email, ccEmails, subject, html, placeholders,
                attachmentsMap, senderDisplayName, null);
    }

    /** As above, with an optional {@code htmlTransform} applied after placeholder substitution. */
    public EmailSendResult sendHtmlEmailWithAttachments(String orgId, String email, List<String> ccEmails,
                                                        String subject, String html, Map<String, Object> placeholders,
                                                        Map<String, byte[]> attachmentsMap, String senderDisplayName,
                                                        UnaryOperator<String> htmlTransform) {
        String renderedSubject = replacePlaceholdersPlain(
                isBlank(subject) ? DEFAULT_SUBJECT : subject, safePlaceholders(placeholders));
        String renderedHtml = applyTransform(
                replacePlaceholders(html, safePlaceholders(placeholders)), htmlTransform);

        List<OutboundEmail.Attachment> attachments = new ArrayList<>();
        if (attachmentsMap != null) {
            attachmentsMap.forEach((fileName, fileBytes) ->
                    buildAttachment(fileName, fileBytes).ifPresent(attachments::add));
        }
        return send(orgId, email, ccEmails, renderedSubject, renderedHtml, attachments, senderDisplayName);
    }

    /** Convenience overload with no CC recipients. */
    public EmailSendResult sendHtmlEmailWithAttachments(String orgId, String email, String subject,
                                                        String html, Map<String, Object> placeholders,
                                                        Map<String, byte[]> attachmentsMap, String senderDisplayName) {
        return sendHtmlEmailWithAttachments(orgId, email, null, subject, html, placeholders,
                attachmentsMap, senderDisplayName);
    }

    private String applyTransform(String html, UnaryOperator<String> htmlTransform) {
        return htmlTransform == null ? html : htmlTransform.apply(html);
    }

    /**
     * Transactional email (e.g. a sign-in code): HTML plus a plain-text part, a unique
     * {@code X-Entity-Ref-ID} so Gmail never threads successive codes, no CC / attachments /
     * tracking. Sent via the platform provider ({@code orgId == null}); the optional
     * {@code resend.transactional-from-email} overrides the from address (display name kept) when the
     * platform provider is Resend.
     */
    public EmailSendResult sendTransactionalEmail(String email, String subject, String html, String text,
                                                  Map<String, Object> placeholders, String senderDisplayName) {
        if (isBlank(email)) throw new IllegalArgumentException("Recipient email is required");
        if (isBlank(html))  throw new IllegalArgumentException("Email HTML content is required");
        Map<String, Object> values = safePlaceholders(placeholders);

        ResolvedEmailConfig cfg = configResolver.resolve(null);
        String fromAddress = cfg.fromEmail();
        // resend.transactional-from-email is a Resend sender address — other providers keep their own.
        if (!isBlank(transactionalFromEmail)
                && cfg.provider() == com.braify.feature.emailconfig.model.OrgEmailConfig.EmailProvider.RESEND) {
            String t = transactionalFromEmail.trim();
            fromAddress = t.contains("<") && t.contains(">") ? t.substring(t.indexOf('<') + 1, t.lastIndexOf('>')).trim() : t;
        }
        String fromName = !isBlank(senderDisplayName) ? senderDisplayName.trim() : cfg.fromName();

        OutboundEmail message = new OutboundEmail(
                fromAddress, fromName, cfg.replyTo(), email, null,
                replacePlaceholdersPlain(isBlank(subject) ? DEFAULT_SUBJECT : subject, values),
                replacePlaceholders(html, values), null,
                isBlank(text) ? null : replacePlaceholdersPlain(text, values),
                Map.of("X-Entity-Ref-ID", java.util.UUID.randomUUID().toString()));

        EmailSendResult result = senderFactory.get(cfg.provider()).send(cfg, message);
        log.info("Transactional email sent via {} (source={}) to {}", cfg.provider(), cfg.source(), email);
        return result;
    }

    // ── Internal ───────────────────────────────────────────────────────────────

    private EmailSendResult sendTemplatedEmail(String orgId, String email, String templateName,
                                               String subject, Map<String, Object> placeholders,
                                               List<OutboundEmail.Attachment> attachments) {
        String htmlTemplateContent = loadHtmlContentFromS3(templateName);
        String renderedHtml = replacePlaceholders(htmlTemplateContent, safePlaceholders(placeholders));
        String renderedSubject = replacePlaceholdersPlain(
                isBlank(subject) ? DEFAULT_SUBJECT : subject, safePlaceholders(placeholders));
        return send(orgId, email, null, renderedSubject, renderedHtml, attachments, null);
    }

    /** The single choke point: resolve config, build the message, dispatch to the provider adapter. */
    private EmailSendResult send(String orgId, String email, List<String> ccEmails,
                                 String subject, String html,
                                 List<OutboundEmail.Attachment> attachments, String senderDisplayName) {
        if (isBlank(email)) {
            throw new IllegalArgumentException("Recipient email is required");
        }
        if (isBlank(html)) {
            throw new IllegalArgumentException("Email HTML content is required");
        }

        ResolvedEmailConfig cfg = configResolver.resolve(orgId);

        String fromName = !isBlank(senderDisplayName) ? senderDisplayName.trim() : cfg.fromName();

        OutboundEmail message = new OutboundEmail(
                cfg.fromEmail(), fromName, cfg.replyTo(),
                email, cleanCc(email, ccEmails), subject, html, attachments);

        EmailSendResult result;
        try {
            result = senderFactory.get(cfg.provider()).send(cfg, message);
        } catch (RuntimeException e) {
            // The org's own domain was rejected (DNS removed, domain deleted in Resend…): stop using
            // it and deliver this email from the platform sender instead — nothing was sent yet.
            if (cfg.source() != ResolvedEmailConfig.Source.ORG_DOMAIN
                    || !com.braify.feature.emaildomain.service.SendingDomainHealth.isDomainProblem(e)) throw e;
            sendingDomainHealth.markRejected(orgId, e.getMessage());
            ResolvedEmailConfig fb = configResolver.resolvePlatform();
            OutboundEmail retry = new OutboundEmail(fb.fromEmail(), !isBlank(senderDisplayName) ? senderDisplayName.trim() : fb.fromName(),
                    cfg.replyTo() != null ? cfg.replyTo() : fb.replyTo(), email, cleanCc(email, ccEmails), subject, html, attachments);
            result = senderFactory.get(fb.provider()).send(fb, retry);
            cfg = fb;
        }
        log.debug("Email dispatched via {} (source={}) to {}", cfg.provider(), cfg.source(), email);
        return result;
    }

    /** Plain address check — what every provider accepts (no display names, spaces or separators). */
    private static final java.util.regex.Pattern CC_ADDRESS =
            java.util.regex.Pattern.compile("^[^\\s@<>()\\[\\],;:\"]+@[^\\s@<>()\\[\\],;:\"]+\\.[^\\s@<>()\\[\\],;:\"]+$");

    /**
     * CC list safe to hand to a provider: trimmed, de-duplicated (case-insensitive), without the
     * main recipient, and without malformed addresses. A single bad CC (e.g. from a bulk sheet's
     * CC column) used to make the provider reject the whole email, so the recipient got nothing;
     * now it is dropped with a warning and the email still goes out.
     */
    static List<String> cleanCc(String recipient, List<String> ccEmails) {
        if (ccEmails == null || ccEmails.isEmpty()) return ccEmails;
        List<String> out = new ArrayList<>(ccEmails.size());
        List<String> dropped = new ArrayList<>();
        for (String raw : ccEmails) {
            String cc = raw == null ? "" : raw.trim();
            if (cc.isEmpty()) continue;
            if (!CC_ADDRESS.matcher(cc).matches()) { dropped.add(cc); continue; }
            if (cc.equalsIgnoreCase(recipient == null ? "" : recipient.trim())) continue;
            if (out.stream().noneMatch(cc::equalsIgnoreCase)) out.add(cc);
        }
        if (!dropped.isEmpty()) log.warn("Dropped {} invalid CC address(es) for email to {}: {}", dropped.size(), recipient, dropped);
        return out;
    }

    private String loadHtmlContentFromS3(String templateName) {
        if (isBlank(templateBucketUrl)) {
            throw new IllegalStateException("emailDispatcher.template-bucket-url is not configured");
        }
        if (isBlank(templateName)) {
            throw new IllegalArgumentException("Template name is required");
        }

        String normalizedBaseUrl = templateBucketUrl.endsWith("/") ? templateBucketUrl : templateBucketUrl + "/";
        URI templateUri = UriComponentsBuilder
                .fromUriString(normalizedBaseUrl)
                .path(templateName + ".html")
                .build()
                .toUri();

        try (var in = templateUri.toURL().openStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Could not load email template " + templateName + " from " + templateUri, e);
        }
    }

    private Optional<OutboundEmail.Attachment> buildAttachment(String fileName, byte[] fileBytes) {
        if (isBlank(fileName) || fileBytes == null || fileBytes.length == 0) {
            return Optional.empty();
        }
        return Optional.of(new OutboundEmail.Attachment(fileName, fileBytes));
    }

    /** {@code {{{key}}}} (group 1, inserted as-is) or {@code {{key}}} (group 2, escaped in HTML). */
    private static final java.util.regex.Pattern TOKEN = java.util.regex.Pattern.compile(
            "\\{\\{\\{\\s*([^{}]+?)\\s*}}}|\\{\\{\\s*([^{}]+?)\\s*}}");

    /**
     * Fills {@code {{key}}} tokens in an email's HTML body (spaces inside the braces allowed, as in
     * PDFs). Values are text: they are HTML-escaped, so nothing a caller or a signer supplies can
     * add markup or links. Two ways to insert HTML on purpose: a {@link SafeHtml} value (our own
     * code), or a {@code {{{key}}}} token (the template author's choice). A token with no value is
     * removed.
     */
    static String replacePlaceholders(String template, Map<String, Object> values) {
        return fill(template, values, true);
    }

    /** As {@link #replacePlaceholders} for a subject or plain-text part: nothing is escaped. */
    static String replacePlaceholdersPlain(String template, Map<String, Object> values) {
        return fill(template, values, false);
    }

    private static String fill(String template, Map<String, Object> values, boolean html) {
        String text = Objects.toString(template, "");
        if (text.indexOf("{{") < 0) return text;
        java.util.regex.Matcher m = TOKEN.matcher(text);
        StringBuilder out = new StringBuilder(text.length());
        while (m.find()) {
            boolean raw = m.group(1) != null;
            Object v = values.get(raw ? m.group(1) : m.group(2));
            String s = v == null ? "" : v.toString();
            if (html && !raw && !(v instanceof SafeHtml)) s = SafeHtml.esc(s);
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(s));
        }
        m.appendTail(out);
        return out.toString();
    }

    private Map<String, Object> safePlaceholders(Map<String, Object> placeholders) {
        return placeholders != null ? placeholders : Collections.emptyMap();
    }

    private boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
