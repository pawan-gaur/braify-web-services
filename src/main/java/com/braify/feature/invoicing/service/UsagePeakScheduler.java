package com.braify.feature.invoicing.service;

import com.braify.feature.fileupload.repository.OrgFileUsageRepository;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/**
 * Hourly: records each organisation's active users and storage in use into today's ledger row as
 * peaks ($max), so invoices can bill the highest value of the period.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UsagePeakScheduler {

    private final OrganizationRepository orgRepo;
    private final OrgFileUsageRepository fileUsage;
    private final MongoTemplate mongo;
    private final UsageLedger ledger;
    private final SchedulerLock schedulerLock;
    private final ErrorReporter errorReporter;

    @Scheduled(fixedDelay = 3_600_000L, initialDelay = 300_000L)
    public void snapshot() {
        schedulerLock.runLocked("usage-peaks", Duration.ofMinutes(50), () -> {
            try {
                snapshotOnce(LocalDate.now());
            } catch (Exception e) {
                log.error("Usage peak snapshot failed: {}", e.getMessage(), e);
                errorReporter.reportJob("Usage peak snapshot", e);
            }
        });
    }

    void snapshotOnce(LocalDate today) {
        Map<String, Long> users = activeUsersByOrg();
        Map<String, OrgFileUsageRepository.Usage> storage = fileUsage.activeUsageByOrg();
        int n = 0;
        for (Organization org : orgRepo.findSummariesByDeletedFalse()) {
            long u = users.getOrDefault(org.getId(), 0L);
            var s = storage.get(org.getId());
            long mb = s != null ? (long) Math.ceil(s.totalMb()) : 0L;
            ledger.recordPeaks(org.getId(), today, u, mb);
            n++;
        }
        log.debug("Usage peaks recorded for {} organisation(s)", n);
    }

    private Map<String, Long> activeUsersByOrg() {
        Map<String, Long> out = new HashMap<>();
        var agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("active").is(true).and("organizationId").ne(null)),
                Aggregation.group("organizationId").count().as("n"));
        for (org.bson.Document d : mongo.aggregate(agg, "users", org.bson.Document.class).getMappedResults()) {
            if (d.get("_id") != null && d.get("n") instanceof Number num) out.put(d.get("_id").toString(), num.longValue());
        }
        return out;
    }
}
