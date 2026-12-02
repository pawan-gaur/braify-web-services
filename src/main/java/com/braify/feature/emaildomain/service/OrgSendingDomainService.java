package com.braify.feature.emaildomain.service;

import com.braify.config.infra.email.EmailConfigResolver;
import com.braify.config.infra.email.EmailSendResult;
import com.braify.config.infra.email.EmailSenderFactory;
import com.braify.config.infra.email.OutboundEmail;
import com.braify.config.infra.email.ResolvedEmailConfig;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.braify.feature.emaildomain.repository.OrgSendingDomainRepository;
import com.braify.feature.emaillog.model.EmailLog;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.emailconfig.model.OrgEmailConfig;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * An organisation's sending domain on the platform's Resend account: add it (Resend returns the DNS
 * records to publish), verify, refresh, change the sender, remove, send a test. Platform Admins for
 * any organisation; Org Admins for their own.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrgSendingDomainService {

    static final Set<String> REGIONS = Set.of("us-east-1", "eu-west-1", "sa-east-1", "ap-northeast-1");
    static final long CHECK_HOURS = 72;
    private static final Pattern DOMAIN = Pattern.compile("^(?=.{4,253}$)([a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?\\.)+[a-z]{2,63}$");
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");
    /** Mailbox providers nobody can verify (and must never be impersonated). */
    static final Set<String> PUBLIC_MAIL = Set.of("gmail.com", "googlemail.com", "yahoo.com", "outlook.com", "hotmail.com",
            "live.com", "msn.com", "icloud.com", "me.com", "aol.com", "proton.me", "protonmail.com", "zoho.com",
            "yandex.com", "gmx.com", "mail.com", "rediffmail.com");

    private final OrgSendingDomainRepository repo;
    private final OrganizationRepository orgRepo;
    private final ResendDomainApi resend;
    private final EmailConfigResolver resolver;
    private final EmailSenderFactory senders;
    private final EmailLogService emailLog;
    private final AuditLogService audit;
    private final com.braify.feature.billing.service.PlanAccessService planAccess;

    @Value("${resend.admin-api-key:}")
    private String adminApiKey;
    @Value("${resend.from-email:}")
    private String platformFrom;

    public record AddRequest(String domain, String fromEmail, String fromName, String replyTo, String region) {}
    public record SenderRequest(String fromEmail, String fromName, String replyTo, Boolean enabled) {}

    // ── Read ─────────────────────────────────────────────────────────────────

    public Map<String, Object> view(String orgId, AppUser caller) {
        Organization org = requireAccess(orgId, caller);
        Map<String, Object> out = new LinkedHashMap<>();
        OrgSendingDomain d = repo.findByOrgId(orgId).orElse(null);
        out.put("domain", d);
        out.put("inUse", d != null && d.isEnabled() && d.getStatus() == OrgSendingDomain.Status.VERIFIED && !hasOwnProvider(org));
        out.put("ownProviderOverrides", hasOwnProvider(org));
        out.put("platformResendAvailable", resolver.platformResendKey() != null);
        out.put("platformSender", platformFrom);
        return out;
    }

    // ── Write ────────────────────────────────────────────────────────────────

    public OrgSendingDomain add(String orgId, AddRequest req, AppUser caller) {
        requireAccess(orgId, caller);
        // Team plan and above for Org Admins; a Platform Admin can set one up for any org (onboarding).
        if (caller.getRole() != AppUser.Role.PLATFORM_ADMIN) planAccess.requireSendingDomain(orgId);
        if (repo.findByOrgId(orgId).isPresent()) {
            throw new IllegalStateException("This organisation already has a sending domain. Remove it first to use another one.");
        }
        if (req == null) throw new IllegalArgumentException("Domain details are required");
        String domain = normaliseDomain(req.domain());
        String region = req.region() == null || req.region().isBlank() ? "us-east-1" : req.region().trim();
        if (!REGIONS.contains(region)) throw new IllegalArgumentException("Unknown region: " + region);
        String fromEmail = sender(req.fromEmail(), domain);
        if (repo.findByDomain(domain).isPresent()) {
            throw new IllegalStateException(domain + " is already used by another organisation.");
        }
        ResendDomainApi.DomainInfo info = resend.create(apiKey(), domain, region);
        LocalDateTime now = LocalDateTime.now();
        OrgSendingDomain d = OrgSendingDomain.builder()
                .orgId(orgId).domain(domain).region(region)
                .resendDomainId(info.id()).status(OrgSendingDomain.Status.fromResend(info.status())).records(info.records())
                .fromEmail(fromEmail).fromName(text(req.fromName(), 100, "Sender name")).replyTo(replyTo(req.replyTo()))
                .enabled(true).checkUntil(now.plusHours(CHECK_HOURS)).lastCheckedAt(now)
                .createdAt(now).createdBy(caller.getEmail()).updatedAt(now).updatedBy(caller.getEmail())
                .build();
        try {
            d = repo.save(d);
        } catch (DuplicateKeyException race) {
            safeRemove(info.id());
            throw new IllegalStateException(domain + " is already used by another organisation.");
        }
        log(orgId, AuditLog.Action.CREATED, Map.of("domain", domain, "fromEmail", fromEmail), caller);
        return d;
    }

    public OrgSendingDomain updateSender(String orgId, SenderRequest req, AppUser caller) {
        requireAccess(orgId, caller);
        OrgSendingDomain d = require(orgId);
        if (req == null) throw new IllegalArgumentException("Sender details are required");
        d.setFromEmail(sender(req.fromEmail(), d.getDomain()));
        d.setFromName(text(req.fromName(), 100, "Sender name"));
        d.setReplyTo(replyTo(req.replyTo()));
        if (req.enabled() != null) d.setEnabled(req.enabled());
        stamp(d, caller);
        d = repo.save(d);
        log(orgId, AuditLog.Action.UPDATED, Map.of("fromEmail", d.getFromEmail(), "enabled", d.isEnabled()), caller);
        return d;
    }

    /** Asks Resend to check the DNS records now, then reads back the status. */
    public OrgSendingDomain verify(String orgId, AppUser caller) {
        requireAccess(orgId, caller);
        OrgSendingDomain d = require(orgId);
        resend.verify(apiKey(), d.getResendDomainId());
        d.setCheckUntil(LocalDateTime.now().plusHours(CHECK_HOURS));
        return refresh(d, caller != null ? caller.getEmail() : null);
    }

    public OrgSendingDomain refresh(String orgId, AppUser caller) {
        requireAccess(orgId, caller);
        return refresh(require(orgId), caller != null ? caller.getEmail() : null);
    }

    /** Reads Resend's status and records into {@code d}. Used by the re-check job too. */
    public OrgSendingDomain refresh(OrgSendingDomain d, String by) {
        ResendDomainApi.DomainInfo info = resend.get(apiKey(), d.getResendDomainId());
        OrgSendingDomain.Status before = d.getStatus();
        OrgSendingDomain.Status now = OrgSendingDomain.Status.fromResend(info.status());
        d.setStatus(now);
        if (!info.records().isEmpty()) d.setRecords(info.records());
        d.setLastCheckedAt(LocalDateTime.now());
        if (now == OrgSendingDomain.Status.VERIFIED) {
            d.setLastError(null);
            if (before != OrgSendingDomain.Status.VERIFIED) d.setVerifiedAt(LocalDateTime.now());
        }
        d.setUpdatedAt(LocalDateTime.now());
        if (by != null) d.setUpdatedBy(by);
        return repo.save(d);
    }

    public void remove(String orgId, AppUser caller) {
        requireAccess(orgId, caller);
        OrgSendingDomain d = require(orgId);
        resend.remove(apiKey(), d.getResendDomainId());
        repo.delete(d);
        log(orgId, AuditLog.Action.DELETED, Map.of("domain", d.getDomain()), caller);
    }

    /** Sends one email from the domain (even if the org's own provider would normally win). */
    public Map<String, Object> sendTest(String orgId, String to, AppUser caller) {
        requireAccess(orgId, caller);
        OrgSendingDomain d = require(orgId);
        if (d.getStatus() != OrgSendingDomain.Status.VERIFIED) {
            throw new IllegalStateException("The domain isn't verified yet, so it can't send.");
        }
        String recipient = to == null ? "" : to.trim();
        if (!EMAIL.matcher(recipient).matches()) throw new IllegalArgumentException("Enter a valid test recipient");
        ResolvedEmailConfig cfg = new ResolvedEmailConfig(com.braify.feature.emailconfig.model.OrgEmailConfig.EmailProvider.RESEND,
                d.getFromEmail(), d.getFromName(), d.getReplyTo(), apiKey(), null, null, null, null, null, null, true,
                ResolvedEmailConfig.Source.ORG_DOMAIN);
        String subject = "Test email from " + d.getDomain();
        String html = "<div style=\"font-family:Arial,sans-serif;font-size:14px;color:#0f172a\"><p>This is a test email sent from <b>"
                + org.springframework.web.util.HtmlUtils.htmlEscape(d.getFromEmail()) + "</b> through Braify.</p>"
                + "<p>If you received it, the domain is set up correctly.</p></div>";
        try {
            EmailSendResult r = emailLog.recorded(EmailLog.builder().orgId(orgId).category(EmailLog.Category.OTHER)
                            .recipient(recipient).subject(subject).createdBy(caller.getId()).build(),
                    () -> senders.get(cfg.provider()).send(cfg, new OutboundEmail(cfg.fromEmail(), cfg.fromName(), cfg.replyTo(),
                            recipient, null, subject, html, List.of())));
            return Map.of("success", true, "message", "Test email sent to " + recipient + " from " + d.getFromEmail() + ".",
                    "id", r != null && r.getId() != null ? r.getId() : "");
        } catch (Exception e) {
            return Map.of("success", false, "message", "Test failed: " + e.getMessage());
        }
    }

    // ── Validation ───────────────────────────────────────────────────────────

    /** "https://Mail.EdenCare.com/" → "mail.edencare.com"; rejects public mailbox and platform domains. */
    String normaliseDomain(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("Domain is required");
        String d = raw.trim().toLowerCase(Locale.ROOT).replaceFirst("^[a-z]+://", "");
        if (d.contains("@")) d = d.substring(d.lastIndexOf('@') + 1);
        int slash = d.indexOf('/');
        if (slash >= 0) d = d.substring(0, slash);
        d = d.replaceAll("\\.+$", "");
        if (!DOMAIN.matcher(d).matches()) throw new IllegalArgumentException("Enter a domain like mail.yourcompany.com");
        for (String p : PUBLIC_MAIL) {
            if (d.equals(p) || d.endsWith("." + p)) throw new IllegalArgumentException(p + " can't be used — use a domain the organisation owns.");
        }
        String platform = platformDomain();
        if (platform != null && (d.equals(platform) || d.endsWith("." + platform))) {
            throw new IllegalArgumentException(d + " is the platform's own domain.");
        }
        return d;
    }

    static String sender(String fromEmail, String domain) {
        String f = fromEmail == null ? "" : fromEmail.trim().toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(f).matches()) throw new IllegalArgumentException("Enter the sender address, e.g. noreply@" + domain);
        if (!f.endsWith("@" + domain)) throw new IllegalArgumentException("The sender address must be on " + domain + " (e.g. noreply@" + domain + ")");
        return f;
    }

    private static String replyTo(String s) {
        if (s == null || s.isBlank()) return null;
        String v = s.trim().toLowerCase(Locale.ROOT);
        if (!EMAIL.matcher(v).matches()) throw new IllegalArgumentException("Reply-to must be a valid email address");
        return v;
    }

    private static String text(String s, int max, String what) {
        if (s == null || s.isBlank()) return null;
        String t = s.trim();
        if (t.length() > max) throw new IllegalArgumentException(what + " is too long (max " + max + ")");
        return t;
    }

    private String platformDomain() {
        if (platformFrom == null || platformFrom.isBlank()) return null;
        String f = platformFrom.contains("<") ? platformFrom.substring(platformFrom.indexOf('<') + 1, platformFrom.lastIndexOf('>')) : platformFrom;
        int at = f.lastIndexOf('@');
        if (at < 0) return null;
        String host = f.substring(at + 1).trim().toLowerCase(Locale.ROOT);
        // Registrable part (last two labels) so "send.braify.com" protects all of braify.com.
        String[] parts = host.split("\\.");
        return parts.length >= 2 ? parts[parts.length - 2] + "." + parts[parts.length - 1] : host;
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    String apiKey() {
        if (adminApiKey != null && !adminApiKey.isBlank()) return adminApiKey.trim();
        String k = resolver.platformResendKey();
        if (k == null) throw new IllegalStateException("The platform doesn't send through Resend, so organisation domains can't be set up. "
                + "Set the platform email provider to Resend (or RESEND_ADMIN_API_KEY).");
        return k;
    }

    private void safeRemove(String id) {
        try { resend.remove(apiKey(), id); } catch (Exception e) { log.warn("Could not remove orphan Resend domain {}: {}", id, e.getMessage()); }
    }

    private OrgSendingDomain require(String orgId) {
        return repo.findByOrgId(orgId).orElseThrow(() -> new RuntimeException("Sending domain not found"));
    }

    private Organization requireAccess(String orgId, AppUser caller) {
        if (caller == null) throw new AccessDeniedException("Access denied");
        boolean pa = caller.getRole() == AppUser.Role.PLATFORM_ADMIN;
        boolean ownOrgAdmin = caller.getRole() == AppUser.Role.ORG_ADMIN && orgId != null && orgId.equals(caller.getOrganizationId());
        if (!pa && !ownOrgAdmin) throw new AccessDeniedException("Access denied");
        Organization org = orgId == null ? null : orgRepo.findById(orgId).orElse(null);
        if (org == null || org.isDeleted()) throw new RuntimeException("Organization not found");
        return org;
    }

    /** The org's own provider (BYO) is complete, so it is used instead of the domain. */
    static boolean hasOwnProvider(Organization org) {
        OrgEmailConfig c = org.getEmailConfig();
        if (c == null || c.getProvider() == null || c.getFromEmail() == null || c.getFromEmail().isBlank()) return false;
        return switch (c.getProvider()) {
            case RESEND, SENDGRID -> c.getApiKey() != null && !c.getApiKey().isBlank();
            case MAILGUN -> c.getApiKey() != null && !c.getApiKey().isBlank() && c.getMailgunDomain() != null && !c.getMailgunDomain().isBlank();
            case SMTP -> c.getSmtpHost() != null && !c.getSmtpHost().isBlank() && c.getSmtpPort() != null && c.getSmtpPort() > 0;
        };
    }

    private static void stamp(OrgSendingDomain d, AppUser by) {
        d.setUpdatedAt(LocalDateTime.now());
        d.setUpdatedBy(by != null ? by.getEmail() : null);
    }

    private void log(String orgId, AuditLog.Action action, Map<String, Object> changes, AppUser by) {
        try {
            audit.log(orgId, "Email sending domain", action, AuditLog.ResourceType.ORGANIZATION, 0, changes,
                    by != null ? by.getEmail() : "system", orgId);
        } catch (Exception ignored) { /* auditing never blocks the change */ }
    }

    public Optional<OrgSendingDomain> find(String orgId) {
        return repo.findByOrgId(orgId);
    }
}
