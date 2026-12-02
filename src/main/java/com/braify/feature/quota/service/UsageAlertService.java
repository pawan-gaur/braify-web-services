package com.braify.feature.quota.service;

import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.quota.model.OrgUsage;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.user.repository.AppUserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.List;

/**
 * Tells an organisation's Org Admins (bell notification) when a monthly allowance reaches 80% and
 * 100%. Each alert is sent at most once per org, metric, threshold and month: the alert key is
 * added to {@code OrgUsage.alertsSent} with a conditional update, so parallel requests that cross
 * the threshold together notify once. Never throws — alerts must not break the metered action.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class UsageAlertService {

    public static final String LINK = "/settings/billing";

    private final MongoTemplate       mongo;
    private final AppUserRepository   users;
    private final NotificationService notifications;

    /**
     * Called after a counter moved to {@code used}. Fires when {@code used} reaches 80% or 100% of
     * {@code allowance} (≥, so jumps such as bulk counts or daily email totals are caught too).
     *
     * @param key      metric id for the dedupe key ("pdfs", "esign", "docs", "api", "emails")
     * @param label    plural label for the message ("PDFs", "e-sign documents")
     * @param overage  usage above the allowance is billed (Team / Business) rather than blocked
     */
    public void check(String orgId, String key, String label, long used, long allowance, boolean overage) {
        if (orgId == null || allowance <= 0) return;
        try {
            if (used >= allowance) {
                if (mark(orgId, key + "-100")) {
                    notifyAdmins(orgId, "billing.usage.100", overage
                            ? "You've used all " + fmt(allowance) + " " + label + " included this month — extra usage is now billed from your price list."
                            : "You've reached this month's limit of " + fmt(allowance) + " " + label + ". Upgrade your plan to keep going.");
                }
            } else if (used * 10 >= allowance * 8) {
                if (mark(orgId, key + "-80")) {
                    notifyAdmins(orgId, "billing.usage.80", "You've used 80% of this month's " + label + " (" + fmt(used) + " of " + fmt(allowance) + ")."
                            + (overage ? " Extra usage is billed from your price list." : " Upgrade to avoid interruptions."));
                }
            }
        } catch (Exception e) {
            log.warn("Usage alert for org {} ({}) failed: {}", orgId, key, e.getMessage());
        }
    }

    /** True when this month's alert {@code alertKey} was not yet recorded (and records it now). */
    boolean mark(String orgId, String alertKey) {
        LocalDate now = LocalDate.now();
        Query q = Query.query(Criteria.where("organizationId").is(orgId)
                .and("year").is(now.getYear()).and("month").is(now.getMonthValue())
                .and("alertsSent").ne(alertKey));
        try {
            var r = mongo.upsert(q, new Update().addToSet("alertsSent", alertKey), OrgUsage.class);
            return r.getModifiedCount() > 0 || r.getUpsertedId() != null;
        } catch (org.springframework.dao.DuplicateKeyException alreadySent) {
            return false;   // the month's row exists and already has this key (the $ne made the upsert try an insert)
        }
    }

    private void notifyAdmins(String orgId, String type, String title) {
        users.findByOrganizationIdAndActiveTrueAndRoleIn(orgId, List.of(AppUser.Role.ORG_ADMIN))
                .forEach(u -> notifications.notify(orgId, u.getId(), type, title, LINK));
    }

    private static String fmt(long n) {
        return String.format("%,d", n);
    }
}
