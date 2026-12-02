package com.braify.feature.quota.service;

import com.braify.feature.emaillog.service.EmailCounts;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Map;

/**
 * Emails are counted from {@code email_logs}, not by a quota counter, so the 80% / 100% email
 * allowance alerts are checked here every hour (one aggregation for all organisations).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class EmailAllowanceAlertJob {

    private final MongoTemplate     mongo;
    private final EmailCounts       emailCounts;
    private final UsageAlertService alerts;
    private final SchedulerLock     schedulerLock;
    private final ErrorReporter     errorReporter;

    @Scheduled(cron = "0 17 * * * *", zone = "UTC")
    public void run() {
        schedulerLock.runLocked("email-allowance-alerts", Duration.ofMinutes(30), this::check);
    }

    int check() {
        try {
            Map<String, Long> sent = emailCounts.sentByOrgSince(LocalDate.now().withDayOfMonth(1).atStartOfDay());
            int checked = 0;
            for (OrgQuotaConfig cfg : mongo.find(Query.query(Criteria.where("maxEmailsPerMonth").gt(0)), OrgQuotaConfig.class)) {
                long used = sent.getOrDefault(cfg.getOrganizationId(), 0L);
                alerts.check(cfg.getOrganizationId(), "emails", "emails", used, cfg.getMaxEmailsPerMonth(), cfg.isAllowOverage());
                checked++;
            }
            return checked;
        } catch (Exception e) {
            log.error("Email allowance alerts failed: {}", e.getMessage(), e);
            errorReporter.reportJob("Email allowance alerts", e);
            return 0;
        }
    }
}
