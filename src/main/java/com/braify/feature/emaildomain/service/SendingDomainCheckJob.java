package com.braify.feature.emaildomain.service;

import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.braify.feature.emaildomain.model.OrgSendingDomain.Status;
import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Keeps sending-domain status current:
 * <ul>
 *   <li>every 15 minutes — domains waiting for DNS (not started / pending / temporary failure)
 *       until their 72-hour window ends;</li>
 *   <li>daily at 04:00 UTC — verified domains, so removed DNS records are noticed and sends fall
 *       back to the platform address.</li>
 * </ul>
 * Platform Admins and the organisation's Org Admins get a bell notification when a domain becomes
 * verified or stops working.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SendingDomainCheckJob {

    private final MongoTemplate mongo;
    private final OrgSendingDomainService domains;
    private final NotificationService notifications;
    private final SchedulerLock schedulerLock;
    private final ErrorReporter errorReporter;

    @Scheduled(fixedDelay = 900_000L, initialDelay = 180_000L)
    public void checkPending() {
        schedulerLock.runLocked("sending-domains-pending", Duration.ofMinutes(12), () -> run(Query.query(
                Criteria.where("status").in(Status.NOT_STARTED, Status.PENDING, Status.TEMPORARY_FAILURE)
                        .and("checkUntil").gt(LocalDateTime.now()))));
    }

    @Scheduled(cron = "0 0 4 * * *", zone = "UTC")
    public void checkVerified() {
        schedulerLock.runLocked("sending-domains-verified", Duration.ofHours(6), () -> run(Query.query(
                Criteria.where("status").is(Status.VERIFIED))));
    }

    int run(Query q) {
        int changed = 0;
        for (OrgSendingDomain d : mongo.find(q, OrgSendingDomain.class)) {
            Status before = d.getStatus();
            try {
                OrgSendingDomain after = domains.refresh(d, null);
                if (after.getStatus() != before) {
                    changed++;
                    notifyChange(after, before);
                }
            } catch (Exception e) {
                log.warn("Sending domain {} check failed: {}", d.getDomain(), e.getMessage());
                errorReporter.reportJob("Sending domain check", e, d.getOrgId());
            }
        }
        return changed;
    }

    void notifyChange(OrgSendingDomain d, Status before) {
        String title;
        if (d.getStatus() == Status.VERIFIED) title = d.getDomain() + " is verified — emails now go out from " + d.getFromEmail();
        else if (before == Status.VERIFIED || d.getStatus() == Status.FAILED)
            title = d.getDomain() + " stopped working — emails use the Braify sender until the DNS records are fixed";
        else return;
        Query q = Query.query(new Criteria().orOperator(
                Criteria.where("role").is(AppUser.Role.PLATFORM_ADMIN),
                Criteria.where("role").is(AppUser.Role.ORG_ADMIN).and("organizationId").is(d.getOrgId())).and("active").is(true));
        q.fields().include("_id", "role");
        List<AppUser> users = mongo.find(q, AppUser.class);
        for (AppUser u : users) {
            String link = u.getRole() == AppUser.Role.PLATFORM_ADMIN
                    ? "/admin/organizations/" + d.getOrgId() + "?tab=Email" : "/settings/org-settings";
            try {
                notifications.notify(d.getOrgId(), u.getId(), "EMAIL_DOMAIN", title, link);
            } catch (Exception e) {
                log.warn("Domain notification for {} failed: {}", u.getId(), e.getMessage());
            }
        }
    }
}
