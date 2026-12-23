package com.braify.feature.email.service;

import org.springframework.security.access.AccessDeniedException;
import com.braify.config.infra.email.CssInliner;
import com.braify.config.infra.email.EmailDispatcher;
import com.braify.feature.email.dto.SendEmailRequest;
import com.braify.feature.email.dto.SendEmailResponse;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.email.model.EmailTemplate;
import com.braify.feature.email.model.EmailTemplateVersion;
import com.braify.feature.email.repository.EmailTemplateRepository;
import com.braify.feature.pdf.service.PlaceholderService;
import com.braify.config.infra.email.EmailSendResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmailTemplateService {

    private final EmailTemplateRepository      emailTemplateRepository;
    private final PlaceholderService           placeholderService;
    private final EmailTemplateVersionService  versionService;
    private final AuditLogService              auditLogService;
    private final EmailDispatcher              emailDispatcher;
    private final com.braify.feature.emaillog.service.EmailLogService emailLogService;
    private final CssInliner                   cssInliner;
    private final com.braify.feature.sharing.service.SharedTemplateAccess sharedAccess;
    private final com.braify.feature.placeholder.service.GlobalPlaceholderService globalPlaceholderService;

    private static final AuditLog.ResourceType RESOURCE = AuditLog.ResourceType.EMAIL_TEMPLATE;

    // ── Read ─────────────────────────────────────────────────────────────────

    public List<EmailTemplate> findAll(AppUser currentUser) {
        log.debug("findAll email templates for user='{}' org='{}'", currentUser.getEmail(), currentUser.getOrganizationId());
        // INTERNAL system templates are managed separately and never shown in the org UI.
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN) {
            return emailTemplateRepository.findSummariesByType(com.braify.shared.TemplateType.EXTERNAL);
        }
        return emailTemplateRepository.findSummariesByOrganizationIdAndType(
                currentUser.getOrganizationId(), com.braify.shared.TemplateType.EXTERNAL);
    }

    /**
     * Platform-admin only: the INTERNAL system templates (invite, password reset,
     * onboarding, e-sign). Non-admins get an empty list.
     */
    public List<EmailTemplate> findInternal(AppUser currentUser) {
        if (currentUser.getRole() != AppUser.Role.PLATFORM_ADMIN) {
            return java.util.List.of();
        }
        return emailTemplateRepository.findSummariesByType(com.braify.shared.TemplateType.INTERNAL);
    }

    /**
     * Throws if the template is deleted, not found, or inaccessible. A template shared with the
     * user's org (VIEW / USE) is readable too — mutations still require ownership.
     */
    public EmailTemplate findById(String id, AppUser currentUser) {
        try {
            return findOwned(id, currentUser);
        } catch (RuntimeException notOwned) {
            if (currentUser.getOrganizationId() != null
                    && sharedAccess.grant(id, com.braify.feature.sharing.model.SharedTemplate.TemplateType.EMAIL_TEMPLATE,
                            currentUser.getOrganizationId()).isPresent()) {
                return emailTemplateRepository.findByIdAndDeletedFalse(id).orElseThrow(() -> notOwned);
            }
            throw notOwned;
        }
    }

    /** Like {@link #findById} but only for the owning org (or a Platform Admin) — no shares. */
    public EmailTemplate findOwned(String id, AppUser currentUser) {
        log.debug("findById email template id='{}' user='{}'", id, currentUser.getEmail());
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN) {
            return emailTemplateRepository.findByIdAndDeletedFalse(id)
                    .orElseThrow(() -> {
                        log.warn("Email template not found: id='{}'", id);
                        return new RuntimeException("Email template not found: " + id);
                    });
        }
        return emailTemplateRepository.findByIdAndOrganizationIdAndDeletedFalse(
                        id, currentUser.getOrganizationId())
                .orElseThrow(() -> {
                    log.warn("Email template not found: id='{}' org='{}'", id, currentUser.getOrganizationId());
                    return new RuntimeException("Email template not found: " + id);
                });
    }

    // ── Create ───────────────────────────────────────────────────────────────

    public EmailTemplate create(EmailTemplate template, AppUser currentUser) {
        log.info("Creating email template name='{}' by '{}'", template.getName(), currentUser.getEmail());
        template.setId(null);
        template.setDeleted(false);
        template.setCurrentVersion(0);
        template.setOrganizationId(currentUser.getOrganizationId());
        template.setCreatedBy(currentUser.getId());
        // Never from the request body: system (INTERNAL) templates are created by the seeder only.
        // A tenant-made "INTERNAL" template could otherwise be picked up as a platform email.
        template.setType(com.braify.shared.TemplateType.EXTERNAL);
        template.setCustomized(false);
        template.setCode(normalizeCode(template.getCode()));
        if (template.getCode() != null)
            assertCodeAvailable(currentUser.getOrganizationId(), template.getCode());
        template.setPlaceholders(
                placeholderService.extractPlaceholders(template.getHtmlContent()));

        EmailTemplate saved = emailTemplateRepository.save(template);

        versionService.snapshot(saved, "Initial version", currentUser.getId());
        emailTemplateRepository.save(saved);

        auditLogService.log(saved.getId(), saved.getName(),
                AuditLog.Action.CREATED, RESOURCE, saved.getCurrentVersion(), null,
                currentUser.getEmail(), saved.getOrganizationId());

        log.info("Email template created: id='{}' name='{}'", saved.getId(), saved.getName());
        return saved;
    }

    // ── Update ───────────────────────────────────────────────────────────────

    public EmailTemplate update(String id, EmailTemplate incoming, AppUser currentUser) {
        log.info("Updating email template id='{}' by '{}'", id, currentUser.getEmail());
        EmailTemplate existing = findById(id, currentUser);
        assertAccess(currentUser, existing.getOrganizationId());

        Map<String, Object> changes = buildChanges(existing, incoming);

        // A Platform Admin editing a system template: keep it across deploys (the seeder used to
        // overwrite every edit on the next restart).
        if (existing.getType() == com.braify.shared.TemplateType.INTERNAL) existing.setCustomized(true);

        existing.setName(incoming.getName());
        existing.setDescription(incoming.getDescription());
        existing.setSubject(incoming.getSubject());
        existing.setPreviewText(incoming.getPreviewText());
        existing.setFromName(incoming.getFromName());
        existing.setCategory(blankToNull(incoming.getCategory()));
        existing.setTags(blankToNull(incoming.getTags()));
        existing.setHtmlContent(incoming.getHtmlContent());
        existing.setCssContent(incoming.getCssContent());
        existing.setGjsData(incoming.getGjsData());
        // Only touch the code when a new, non-blank one is supplied (ordinary saves omit it).
        String incomingCode = normalizeCode(incoming.getCode());
        if (incomingCode != null && !incomingCode.equals(existing.getCode())) {
            assertCodeAvailable(existing.getOrganizationId(), incomingCode);
            existing.setCode(incomingCode);
        }
        existing.setPlaceholders(
                placeholderService.extractPlaceholders(incoming.getHtmlContent()));

        EmailTemplate saved = emailTemplateRepository.save(existing);

        versionService.snapshot(saved, "Updated", currentUser.getId());
        emailTemplateRepository.save(saved);

        auditLogService.log(saved.getId(), saved.getName(),
                AuditLog.Action.UPDATED, RESOURCE, saved.getCurrentVersion(), changes,
                currentUser.getEmail(), saved.getOrganizationId());

        log.info("Email template '{}' updated to version {}", id, saved.getCurrentVersion());
        return saved;
    }

    // ── Clone ────────────────────────────────────────────────────────────────

    /**
     * Duplicates an email template into the caller's org — copies all content, appends
     * {@code _clone} to the code and name (or uses the supplied overrides). Rejects a duplicate
     * code with 400 so the user can rename.
     */
    public EmailTemplate clone(String id, String codeOverride, String nameOverride, AppUser currentUser) {
        log.info("Cloning email template id='{}' by '{}'", id, currentUser.getEmail());
        EmailTemplate src = findById(id, currentUser);
        assertAccess(currentUser, src.getOrganizationId());

        EmailTemplate copy = new EmailTemplate();
        copy.setName(nameOverride != null && !nameOverride.isBlank()
                ? nameOverride.trim() : src.getName() + "_clone");
        copy.setDescription(src.getDescription());
        copy.setType(com.braify.shared.TemplateType.EXTERNAL);   // a clone is always a user template
        copy.setSubject(src.getSubject());
        copy.setPreviewText(src.getPreviewText());
        copy.setFromName(src.getFromName());
        copy.setCategory(src.getCategory());
        copy.setTags(src.getTags());
        copy.setHtmlContent(src.getHtmlContent());
        copy.setCssContent(src.getCssContent());
        copy.setPlaceholders(src.getPlaceholders());
        copy.setGjsData(src.getGjsData());
        copy.setOrganizationId(currentUser.getOrganizationId());
        copy.setCreatedBy(currentUser.getId());

        String base = (codeOverride != null && !codeOverride.isBlank())
                ? codeOverride.trim()
                : (src.getCode() != null && !src.getCode().isBlank() ? src.getCode() + "_clone" : null);
        copy.setCode(normalizeCode(base));
        if (copy.getCode() != null)
            assertCodeAvailable(currentUser.getOrganizationId(), copy.getCode());

        EmailTemplate saved = emailTemplateRepository.save(copy);
        versionService.snapshot(saved, "Cloned from " + src.getName(), currentUser.getId());
        emailTemplateRepository.save(saved);

        auditLogService.log(saved.getId(), saved.getName(),
                AuditLog.Action.CREATED, RESOURCE, saved.getCurrentVersion(),
                Map.of("clonedFrom", src.getId()),
                currentUser.getEmail(), saved.getOrganizationId());

        log.info("Email template cloned: '{}' → '{}' (code='{}')", src.getId(), saved.getId(), saved.getCode());
        return saved;
    }

    private String normalizeCode(String code) {
        return (code == null || code.isBlank()) ? null : code.trim();
    }

    private void assertCodeAvailable(String orgId, String code) {
        if (emailTemplateRepository.existsByOrganizationIdAndCodeAndDeletedFalse(orgId, code))
            throw new IllegalArgumentException(
                    "Template code \"" + code + "\" already exists in your organisation. Please choose a different code.");
        if (emailTemplateRepository.existsByCodeAndTypeAndDeletedFalse(code, com.braify.shared.TemplateType.INTERNAL))
            throw new IllegalArgumentException(
                    "Template code \"" + code + "\" is reserved by the system. Please choose a different code.");
    }

    // ── Soft Delete ──────────────────────────────────────────────────────────

    public void delete(String id, AppUser currentUser) {
        log.info("Deleting email template id='{}' by '{}'", id, currentUser.getEmail());
        if (currentUser.getRole() == AppUser.Role.USER) {
            log.warn("Delete rejected — USER role cannot delete email templates, caller='{}'", currentUser.getEmail());
            throw new RuntimeException("Users cannot delete email templates");
        }
        EmailTemplate existing = findById(id, currentUser);
        assertAccess(currentUser, existing.getOrganizationId());

        existing.setDeleted(true);
        existing.setDeletedAt(LocalDateTime.now());
        emailTemplateRepository.save(existing);

        auditLogService.log(existing.getId(), existing.getName(),
                AuditLog.Action.DELETED, RESOURCE, existing.getCurrentVersion(), null,
                currentUser.getEmail(), existing.getOrganizationId());
        log.info("Email template '{}' deleted", id);
    }

    // ── Restore version ──────────────────────────────────────────────────────

    public EmailTemplate restoreVersion(String id, int versionNumber, AppUser currentUser) {
        log.info("Restoring email template id='{}' to version {} by '{}'", id, versionNumber, currentUser.getEmail());
        EmailTemplate existing = findById(id, currentUser);
        assertAccess(currentUser, existing.getOrganizationId());

        EmailTemplateVersion snapshot = versionService.getVersion(id, versionNumber);

        existing.setName(snapshot.getName());
        existing.setDescription(snapshot.getDescription());
        existing.setSubject(snapshot.getSubject());
        existing.setPreviewText(snapshot.getPreviewText());
        existing.setFromName(snapshot.getFromName());
        existing.setHtmlContent(snapshot.getHtmlContent());
        existing.setCssContent(snapshot.getCssContent());
        existing.setGjsData(snapshot.getGjsData());
        existing.setPlaceholders(snapshot.getPlaceholders());

        EmailTemplate saved = emailTemplateRepository.save(existing);

        versionService.snapshot(saved, "Restored from v" + versionNumber, currentUser.getId());
        emailTemplateRepository.save(saved);

        auditLogService.log(saved.getId(), saved.getName(),
                AuditLog.Action.RESTORED, RESOURCE, saved.getCurrentVersion(),
                Map.of("restoredFromVersion", versionNumber),
                currentUser.getEmail(), saved.getOrganizationId());

        log.info("Email template '{}' restored to version {} (new version={})", id, versionNumber, saved.getCurrentVersion());
        return saved;
    }

    // ── Send ─────────────────────────────────────────────────────────────────

    /**
     * Sends the rendered HTML of an email template to the specified recipient
     * via Resend, substituting any supplied placeholder values, and writes a
     * SENT audit-log entry.
     *
     * @param id      Email template ID
     * @param req     Recipient, optional subject override, placeholder map
     * @param caller  Authenticated user performing the action
     * @return        Resend message ID + metadata
     */
    /** HTML ready to send + the placeholder values to merge into it. */
    public record Rendered(String html, Map<String, Object> placeholders) {}

    /**
     * The one way to prepare an email template for sending (UI and external API): CSS inlined
     * (GrapesJS styles are class-based) and the sending org's global placeholders layered under
     * the supplied values (explicit non-blank values win; globals fill everything else).
     */
    public Rendered renderForSend(EmailTemplate template, String sendingOrgId, Map<String, ?> values) {
        Map<String, Object> overrides = values != null ? new LinkedHashMap<>(values) : null;
        return new Rendered(
                withPreheader(cssInliner.inline(template.getHtmlContent(), template.getCssContent()), template.getPreviewText()),
                globalPlaceholderService.mergeForOrg(sendingOrgId, overrides));
    }

    /** The template's "From name", or null for the org / provider default. */
    public static String senderName(EmailTemplate t) {
        return t.getFromName() != null && !t.getFromName().isBlank() ? t.getFromName().trim() : null;
    }

    /**
     * Adds the inbox preview line (preheader): a hidden block at the start of the body that mail
     * clients show next to the subject. The template's "Preview text" was stored but never sent.
     */
    public static String withPreheader(String html, String previewText) {
        if (previewText == null || previewText.isBlank() || html == null) return html;
        String text = previewText.trim().replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
        String block = "<div style=\"display:none;font-size:1px;line-height:1px;max-height:0;max-width:0;"
                + "opacity:0;overflow:hidden;mso-hide:all;\">" + text + "</div>";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<body[^>]*>", java.util.regex.Pattern.CASE_INSENSITIVE).matcher(html);
        return m.find() ? html.substring(0, m.end()) + block + html.substring(m.end()) : block + html;
    }

    public SendEmailResponse sendEmail(String id, SendEmailRequest req, AppUser caller) {
        log.info("Sending email from template id='{}' to='{}' by '{}'", id, req.getTo(), caller.getEmail());
        if (req.getTo() == null || req.getTo().isBlank()) {
            log.warn("Send email rejected for template '{}': no recipient address", id);
            throw new IllegalArgumentException("Recipient email address is required");
        }

        EmailTemplate template = findById(id, caller);
        sharedAccess.requireUse(template.getId(), com.braify.feature.sharing.model.SharedTemplate.TemplateType.EMAIL_TEMPLATE,
                template.getOrganizationId(), caller);
        // A shared template is sent by (and logged / branded for) the caller's org.
        final String sendingOrgId = com.braify.feature.sharing.service.SharedTemplateAccess.chargeOrg(caller, template.getOrganizationId());

        // Resolve subject: caller override → template subject → generic fallback
        String subject = (req.getSubject() != null && !req.getSubject().isBlank())
                ? req.getSubject()
                : (template.getSubject() != null && !template.getSubject().isBlank())
                        ? template.getSubject()
                        : "Message from " + (template.getFromName() != null ? template.getFromName() : "Braify");

        Rendered rendered = renderForSend(template, sendingOrgId, req.getPlaceholders());
        Map<String, Object> placeholders = rendered.placeholders();

        final String finalSubject = subject;
        final String finalHtml = rendered.html();
        EmailSendResult resendResponse =
                emailLogService.recorded(
                        com.braify.feature.emaillog.model.EmailLog.builder()
                                .orgId(sendingOrgId)
                                .category(com.braify.feature.emaillog.model.EmailLog.Category.TEMPLATE_SEND)
                                .recipient(req.getTo())
                                .subject(finalSubject)
                                .senderName(template.getFromName())
                                .relatedType(com.braify.feature.emaillog.model.EmailLog.RelatedType.EMAIL_TEMPLATE)
                                .relatedId(template.getId())
                                .createdBy(caller.getId())
                                .build(),
                        () -> emailDispatcher.sendHtmlEmail(
                                sendingOrgId, req.getTo(), finalSubject, finalHtml, placeholders, senderName(template)));

        // Audit the send event
        auditLogService.log(
                template.getId(),
                template.getName(),
                AuditLog.Action.SENT,
                RESOURCE,
                template.getCurrentVersion(),
                Map.of("to", req.getTo(), "subject", subject),
                caller.getEmail(), sendingOrgId);

        log.info("Email sent via template '{}' to='{}' subject='{}'", id, req.getTo(), subject);
        return SendEmailResponse.builder()
                .messageId(resendResponse != null ? resendResponse.getId() : null)
                .to(req.getTo())
                .subject(subject)
                .build();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private void assertAccess(AppUser user, String resourceOrgId) {
        if (user.getRole() == AppUser.Role.PLATFORM_ADMIN) return;
        if (resourceOrgId != null && !resourceOrgId.equals(user.getOrganizationId())) {
            throw new AccessDeniedException("Access denied");
        }
    }

    private Map<String, Object> buildChanges(EmailTemplate old, EmailTemplate incoming) {
        Map<String, Object> changes = new LinkedHashMap<>();
        diffField(changes, "name",        old.getName(),        incoming.getName());
        diffField(changes, "subject",     old.getSubject(),     incoming.getSubject());
        diffField(changes, "fromName",    old.getFromName(),    incoming.getFromName());
        diffField(changes, "description", old.getDescription(), incoming.getDescription());
        return changes.isEmpty() ? null : changes;
    }

    private void diffField(Map<String, Object> out, String field,
                           Object oldVal, Object newVal) {
        if (oldVal == null && newVal == null) return;
        if (oldVal != null && oldVal.equals(newVal)) return;
        out.put(field, Map.of(
                "from", oldVal != null ? oldVal : "",
                "to",   newVal != null ? newVal : ""));
    }

    private static String blankToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
