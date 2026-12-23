package com.braify.feature.support.service;

import com.braify.config.infra.email.EmailBrandVars;
import com.braify.config.infra.email.EmailDispatcher;
import com.braify.feature.email.model.EmailTemplate;
import com.braify.feature.emaillog.model.EmailLog;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.internaltemplate.InternalEmailTemplateService;
import com.braify.feature.internaltemplate.InternalTemplateCodes;
import com.braify.feature.internaltemplate.InternalTemplateProvider;
import com.braify.feature.internaltemplate.InternalTemplateSeed;
import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.user.model.AppUser;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tells every active Platform Admin that a support ticket was opened or reopened: an in-app bell
 * notification always, plus an email — at most {@link #EMAIL_EVENTS_PER_HOUR} alert emails per
 * clock hour platform-wide (cluster-safe counter), so an error storm can't flood inboxes. Repeats
 * of an already-open ticket never alert.
 */
@Slf4j
@Component
public class SupportTicketAlerts implements InternalTemplateProvider {

    static final int EMAIL_EVENTS_PER_HOUR = 20;
    static final String NOTIFICATION_TYPE = "SUPPORT_TICKET";
    private static final String BUDGET_COLLECTION = "support_alert_budget";
    private static final String PLATFORM_NAME = "Braify";
    private static final DateTimeFormatter WHEN = DateTimeFormatter.ofPattern("d MMM yyyy, HH:mm 'UTC'");

    private final MongoTemplate mongo;
    private final NotificationService notifications;
    private final ObjectProvider<EmailDispatcher> emailDispatcher;
    private final ObjectProvider<EmailLogService> emailLog;
    private final ObjectProvider<InternalEmailTemplateService> internalTemplates;
    private final ObjectProvider<EmailBrandVars> brandVars;
    private final String frontendUrl;

    public SupportTicketAlerts(MongoTemplate mongo, NotificationService notifications,
                               ObjectProvider<EmailDispatcher> emailDispatcher,
                               ObjectProvider<EmailLogService> emailLog,
                               ObjectProvider<InternalEmailTemplateService> internalTemplates,
                               ObjectProvider<EmailBrandVars> brandVars,
                               @Value("${app.frontend-url:http://localhost:5173}") String frontendUrl) {
        this.mongo = mongo;
        this.notifications = notifications;
        this.emailDispatcher = emailDispatcher;
        this.emailLog = emailLog;
        this.internalTemplates = internalTemplates;
        this.brandVars = brandVars;
        this.frontendUrl = frontendUrl.replaceAll("/+$", "");
    }

    /** Hour rows of the email budget delete themselves after two days. */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void ensureBudgetIndex() {
        try {
            mongo.indexOps(BUDGET_COLLECTION).ensureIndex(new org.springframework.data.mongodb.core.index.Index()
                    .on("expiresAt", org.springframework.data.domain.Sort.Direction.ASC).expire(0, java.util.concurrent.TimeUnit.SECONDS)
                    .named("ttl_expiresAt"));
        } catch (Exception e) {
            log.warn("Could not ensure TTL index on {}: {}", BUDGET_COLLECTION, e.getMessage());
        }
    }

    public void ticketRaised(SupportTicket t, boolean reopened) {
        List<AppUser> admins = platformAdmins();
        if (admins.isEmpty()) return;

        String title = (reopened ? "Error is back: " : "New error: ") + "#" + t.getNumber() + " " + t.getFeature();
        String link = "/support-tickets/" + t.getId();
        for (AppUser a : admins) {
            try {
                notifications.notify(null, a.getId(), NOTIFICATION_TYPE, ErrorDetails.truncate(title, 200), link);
            } catch (Exception e) {
                log.warn("Support ticket bell for {} failed: {}", a.getId(), e.getMessage());
            }
        }

        if (!claimEmailBudget(LocalDateTime.now())) {
            log.info("Support ticket #{}: email alert skipped (hourly limit of {} reached) — bell only",
                    t.getNumber(), EMAIL_EVENTS_PER_HOUR);
            return;
        }
        for (AppUser a : admins) sendEmail(a, t, reopened);
    }

    /** Active Platform Admins (the only people who may see tickets). */
    List<AppUser> platformAdmins() {
        Query q = Query.query(Criteria.where("role").is(AppUser.Role.PLATFORM_ADMIN).and("active").is(true));
        q.fields().include("_id", "email", "firstName", "lastName", "role");
        return mongo.find(q, AppUser.class);
    }

    /**
     * One slot of this hour's email budget, atomically: the upsert only matches while the count is
     * below the limit; once it's full the insert collides with the existing hour row and fails.
     */
    boolean claimEmailBudget(LocalDateTime now) {
        LocalDateTime hour = now.truncatedTo(ChronoUnit.HOURS);
        String id = hour.toString();
        try {
            mongo.findAndModify(
                    Query.query(Criteria.where("_id").is(id).and("count").lt(EMAIL_EVENTS_PER_HOUR)),
                    new Update().inc("count", 1).setOnInsert("expiresAt", java.util.Date.from(hour.plusDays(2).toInstant(ZoneOffset.UTC))),
                    FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, BUDGET_COLLECTION);
            return true;
        } catch (DuplicateKeyException full) {
            return false;
        } catch (Exception e) {
            log.warn("Support alert budget unavailable ({}); sending anyway", e.getMessage());
            return true;
        }
    }

    private void sendEmail(AppUser to, SupportTicket t, boolean reopened) {
        try {
            Map<String, Object> vars = new HashMap<>();
            EmailBrandVars bv = brandVars.getIfAvailable();
            if (bv != null) vars.putAll(bv.forOrg(null, PLATFORM_NAME));
            vars.put("platformName", PLATFORM_NAME);
            vars.put("headline", reopened ? "A resolved error is happening again" : "A new error was detected");
            vars.put("ticketNumber", String.valueOf(t.getNumber()));
            vars.put("feature", esc(t.getFeature()));
            vars.put("errorType", esc(t.getErrorType()));
            vars.put("errorMessage", esc(ErrorDetails.truncate(t.getMessage(), 500)));
            vars.put("affected", esc(t.getLastActorLabel()));
            vars.put("occurredAt", t.getLastSeenAt() != null ? WHEN.format(t.getLastSeenAt()) : "");
            vars.put("reference", esc(t.getLastReference()));
            vars.put("ticketLink", frontendUrl + "/support-tickets/" + t.getId());
            vars.put("recipientName", esc(to.getFirstName() != null ? to.getFirstName() : "there"));

            var tpl = internalTemplates.getObject().find(InternalTemplateCodes.SUPPORT_TICKET_ALERT);
            String subjectTpl = tpl.map(EmailTemplate::getSubject).filter(s -> !s.isBlank()).orElse(SUBJECT);
            String html = tpl.map(EmailTemplate::getHtmlContent).filter(s -> !s.isBlank()).orElse(HTML);
            // Subject is plain text: substitute raw values here so no HTML entities appear in it.
            String subject = subjectTpl
                    .replace("{{platformName}}", PLATFORM_NAME)
                    .replace("{{headline}}", reopened ? "Error is back" : "New error")
                    .replace("{{ticketNumber}}", String.valueOf(t.getNumber()))
                    .replace("{{feature}}", ErrorDetails.truncate(String.valueOf(t.getFeature()), 120));

            EmailLog spec = EmailLog.builder()
                    .category(EmailLog.Category.OTHER)
                    .recipient(to.getEmail())
                    .subject(subject)
                    .build();
            emailLog.getObject().recorded(spec,
                    () -> emailDispatcher.getObject().sendHtmlEmail(null, to.getEmail(), subject, html, vars));
        } catch (Exception e) {
            log.warn("Support ticket #{} email to {} failed: {}", t.getNumber(), to.getEmail(), e.getMessage());
        }
    }

    private static String esc(String s) {
        return s == null ? "" : s;   // plain text — EmailDispatcher HTML-escapes placeholder values
    }

    // ── INTERNAL template ────────────────────────────────────────────────────

    static final String SUBJECT = "[{{platformName}}] {{headline}} #{{ticketNumber}}: {{feature}}";

    static final String HTML = """
            <div style="background:#F1F5F9;padding:32px 12px;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;">
              <div style="max-width:560px;margin:0 auto;background:#FFFFFF;border-radius:16px;overflow:hidden;border:1px solid #E2E8F0;">
                <div style="padding:22px 32px;border-bottom:1px solid #EEF2F6;">
                  <table role="presentation" cellpadding="0" cellspacing="0" border="0"><tr>
                    <td style="vertical-align:middle;padding-right:10px;">{{brandMark}}</td>
                    <td style="vertical-align:middle;font-size:15px;font-weight:700;color:#0F172A;">{{platformName}} · Support tickets</td>
                  </tr></table>
                </div>
                <div style="padding:28px 32px;">
                  <p style="margin:0 0 6px;font-size:12px;font-weight:700;letter-spacing:0.08em;color:#DC2626;text-transform:uppercase;">Ticket #{{ticketNumber}}</p>
                  <h1 style="margin:0 0 18px;font-size:20px;line-height:1.3;color:#0F172A;">{{headline}}</h1>
                  <p style="margin:0 0 18px;font-size:14px;color:#334155;">Hi {{recipientName}}, an unexpected error was recorded. Details:</p>
                  <table role="presentation" width="100%" cellpadding="0" cellspacing="0" border="0" style="font-size:13px;color:#0F172A;">
                    <tr><td style="padding:6px 0;color:#64748B;width:120px;vertical-align:top;">Functionality</td><td style="padding:6px 0;font-weight:600;">{{feature}}</td></tr>
                    <tr><td style="padding:6px 0;color:#64748B;vertical-align:top;">Error</td><td style="padding:6px 0;font-family:Menlo,Consolas,monospace;font-size:12px;">{{errorType}}</td></tr>
                    <tr><td style="padding:6px 0;color:#64748B;vertical-align:top;">Message</td><td style="padding:6px 0;">{{errorMessage}}</td></tr>
                    <tr><td style="padding:6px 0;color:#64748B;vertical-align:top;">Affected</td><td style="padding:6px 0;">{{affected}}</td></tr>
                    <tr><td style="padding:6px 0;color:#64748B;vertical-align:top;">When</td><td style="padding:6px 0;">{{occurredAt}}</td></tr>
                    <tr><td style="padding:6px 0;color:#64748B;vertical-align:top;">Reference</td><td style="padding:6px 0;font-family:Menlo,Consolas,monospace;">{{reference}}</td></tr>
                  </table>
                  <div style="margin:26px 0 4px;">
                    <a href="{{ticketLink}}" style="display:inline-block;background:{{accent}};color:#FFFFFF;text-decoration:none;font-weight:600;font-size:14px;padding:11px 20px;border-radius:10px;">Open ticket</a>
                  </div>
                  <p style="margin:18px 0 0;font-size:12px;color:#94A3B8;">You get this because you are a Platform Admin. Repeats of an open ticket don't send more emails.</p>
                </div>
              </div>
            </div>
            """;

    @Override
    public List<InternalTemplateSeed> internalTemplateSeeds() {
        return List.of(new InternalTemplateSeed(
                InternalTemplateCodes.SUPPORT_TICKET_ALERT,
                "System — Support: Error ticket alert",
                SUBJECT,
                HTML,
                List.of("platformName", "brandMark", "accent", "headline", "ticketNumber", "feature", "errorType",
                        "errorMessage", "affected", "occurredAt", "reference", "ticketLink", "recipientName")));
    }
}
