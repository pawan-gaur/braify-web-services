package com.braify.feature.invoicing.service;

import com.braify.config.infra.email.EmailDispatcher;
import com.braify.feature.emaillog.model.EmailLog;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

/**
 * Daily at 02:00 UTC: for every organisation with invoice billing on whose previous month hasn't
 * been handled yet, creates a DRAFT for each part of that month not already invoiced (so a month
 * invoiced "to date" gets only the remaining days). Each org's month is handled once — a draft the
 * Platform Admin deletes isn't recreated — and running daily means a missed 1st catches up.
 * Platform Admins get a bell notification and an email when drafts are ready.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MonthlyInvoiceRun {

    private final MongoTemplate mongo;
    private final InvoiceService invoices;
    private final SchedulerLock schedulerLock;
    private final ErrorReporter errorReporter;
    private final NotificationService notifications;
    private final ObjectProvider<EmailDispatcher> dispatcher;
    private final ObjectProvider<EmailLogService> emailLog;

    @Scheduled(cron = "0 0 2 * * *", zone = "UTC")
    public void run() {
        schedulerLock.runLocked("invoice-monthly-run", Duration.ofHours(6), () -> {
            try {
                int created = runFor(YearMonth.now().minusMonths(1));
                if (created > 0) notifyAdmins(created);
            } catch (Exception e) {
                log.error("Monthly invoice run failed: {}", e.getMessage(), e);
                errorReporter.reportJob("Monthly invoice run", e);
            }
        });
    }

    /** @return number of drafts created */
    int runFor(YearMonth month) {
        String key = month.toString();
        Query due = Query.query(new Criteria().andOperator(
                Criteria.where("invoiceBilling").is(true),
                new Criteria().orOperator(Criteria.where("lastAutoRunMonth").is(null), Criteria.where("lastAutoRunMonth").lt(key))));
        int created = 0;
        for (OrgBillingProfile p : mongo.find(due, OrgBillingProfile.class)) {
            try {
                created += runForOrg(p, month);
                mongo.updateFirst(Query.query(Criteria.where("_id").is(p.getOrgId())),
                        new Update().set("lastAutoRunMonth", key), OrgBillingProfile.class);
            } catch (Exception e) {
                // Not marked done → retried tomorrow.
                log.warn("Monthly invoice for org {} ({}) failed: {}", p.getOrgId(), key, e.getMessage());
                errorReporter.reportJob("Monthly invoice run", e, p.getOrgId());
            }
        }
        return created;
    }

    int runForOrg(OrgBillingProfile p, YearMonth month) {
        LocalDate start = LocalDate.parse(p.getBillingStartDate());
        LocalDate from = month.atDay(1).isBefore(start) ? start : month.atDay(1);
        LocalDate to = month.atEndOfMonth();
        if (from.isAfter(to)) return 0;   // billing started after that month
        int n = 0;
        for (InvoiceService.Period gap : invoices.uncovered(p.getOrgId(), from, to)) {
            invoices.generate(p.getOrgId(), gap.from(), gap.to(), Invoice.Origin.AUTOMATIC, null);
            n++;
        }
        return n;
    }

    private void notifyAdmins(int created) {
        Query q = Query.query(Criteria.where("role").is(AppUser.Role.PLATFORM_ADMIN).and("active").is(true));
        q.fields().include("_id", "email");
        List<AppUser> admins = mongo.find(q, AppUser.class);
        String title = created + " draft invoice" + (created == 1 ? " is" : "s are") + " ready to review";
        for (AppUser a : admins) {
            try {
                notifications.notify(null, a.getId(), "INVOICE_DRAFTS", title, "/invoicing?tab=invoices&status=DRAFT");
            } catch (Exception e) {
                log.warn("Invoice draft bell for {} failed: {}", a.getId(), e.getMessage());
            }
            try {
                String html = "<p>" + title + ".</p><p>Review and issue them on the Invoicing page in Braify.</p>";
                emailLog.getObject().recorded(EmailLog.builder().category(EmailLog.Category.OTHER).recipient(a.getEmail())
                                .subject("[Braify] " + title).build(),
                        () -> dispatcher.getObject().sendHtmlEmail(null, a.getEmail(), "[Braify] " + title, html, null));
            } catch (Exception e) {
                log.warn("Invoice draft email to {} failed: {}", a.getEmail(), e.getMessage());
            }
        }
    }
}
