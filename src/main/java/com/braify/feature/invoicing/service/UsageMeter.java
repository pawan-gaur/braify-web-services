package com.braify.feature.invoicing.service;

import com.braify.feature.emaillog.service.EmailCounts;
import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.quota.model.OrgUsage;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Measures an organisation's billable usage for any date range (inclusive, UTC days).
 *
 * <p>Days on or after the ledger start ({@link UsageLedger#startedOn()}) come from the daily ledger
 * and are exact. Earlier days fall back to what was recorded then:
 * <ul>
 *   <li>Emails: {@code email_logs} (exact; nothing was logged before 2026-08-09 → estimated).</li>
 *   <li>E-sign: {@code esign_documents.sentAt}; API calls: {@code api_key_usage_logs.calledAt} (exact).</li>
 *   <li>PDFs, SMS: the monthly {@code org_usage} total (minus what the ledger already holds for that
 *       month), prorated by days when only part of the month is in range → estimated.</li>
 *   <li>Users, storage: today's value → estimated.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class UsageMeter {

    static final int MAX_SPAN_DAYS = 366;

    private final MongoTemplate mongo;
    private final UsageLedger ledger;
    private final EmailCounts emailCounts;
    private final com.braify.feature.fileupload.repository.OrgFileUsageRepository fileUsage;

    public record Measure(BillingMetric metric, BigDecimal quantity, boolean estimated, String note) {}

    public List<Measure> measure(String orgId, LocalDate from, LocalDate to) {
        validate(from, to);
        LocalDate start = ledger.startedOn();
        Range ledgerRange = start == null ? null : Range.of(from.isBefore(start) ? start : from, to);
        Range legacyRange = start == null ? Range.of(from, to) : Range.of(from, to.isBefore(start) ? to : start.minusDays(1));

        List<Measure> out = new ArrayList<>();
        out.add(emails(orgId, from, to));
        out.add(counter(BillingMetric.ESIGN_DOCS, orgId, ledgerRange, legacyRange, "esign", null, start));
        out.add(counter(BillingMetric.PDFS, orgId, ledgerRange, legacyRange, "pdfs", "docsGenerated", start));
        out.add(counter(BillingMetric.SMS, orgId, ledgerRange, legacyRange, "sms", "smsSent", start));
        out.add(counter(BillingMetric.API_CALLS, orgId, ledgerRange, legacyRange, "apiCalls", null, start));
        out.add(peak(BillingMetric.USERS, orgId, ledgerRange, legacyRange));
        out.add(peak(BillingMetric.STORAGE_GB, orgId, ledgerRange, legacyRange));
        return out;
    }

    static void validate(LocalDate from, LocalDate to) {
        if (from == null || to == null) throw new IllegalArgumentException("Start and end dates are required");
        if (to.isBefore(from)) throw new IllegalArgumentException("End date is before start date");
        if (to.isAfter(LocalDate.now())) throw new IllegalArgumentException("End date can't be in the future");
        if (ChronoUnit.DAYS.between(from, to) + 1 > MAX_SPAN_DAYS)
            throw new IllegalArgumentException("A period can be at most " + MAX_SPAN_DAYS + " days");
    }

    /** Inclusive day range; null when empty. */
    record Range(LocalDate from, LocalDate to) {
        static Range of(LocalDate from, LocalDate to) { return to.isBefore(from) ? null : new Range(from, to); }
        LocalDateTime startTime() { return from.atStartOfDay(); }
        LocalDateTime endExclusive() { return to.plusDays(1).atStartOfDay(); }
        long days() { return ChronoUnit.DAYS.between(from, to) + 1; }
    }

    // ── Emails ───────────────────────────────────────────────────────────────

    private Measure emails(String orgId, LocalDate from, LocalDate to) {
        long n = mongo.count(new Query(Criteria.where("status").is("SENT").and("orgId").is(orgId)
                .and("createdAt").gte(from.atStartOfDay()).lt(to.plusDays(1).atStartOfDay())), "email_logs");
        LocalDateTime first = emailCounts.firstLogAt();
        boolean before = first == null || from.atStartOfDay().isBefore(first.toLocalDate().atStartOfDay());
        return new Measure(BillingMetric.EMAILS, BigDecimal.valueOf(n), before,
                before ? "Emails sent before " + (first != null ? first.toLocalDate() : "logging began") + " were not recorded" : null);
    }

    // ── Counters ─────────────────────────────────────────────────────────────

    private Measure counter(BillingMetric metric, String orgId, Range ledgerRange, Range legacyRange,
                            String ledgerField, String monthlyField, LocalDate start) {
        long total = ledgerRange != null ? ledgerSum(orgId, ledgerRange, ledgerField) : 0;
        boolean estimated = false;
        if (legacyRange != null) {
            if (monthlyField == null) {
                total += legacyExact(metric, orgId, legacyRange);
            } else {
                Legacy l = legacyMonthly(orgId, legacyRange, ledgerField, monthlyField, start);
                total += l.value;
                estimated = l.estimated;
            }
        }
        return new Measure(metric, BigDecimal.valueOf(total), estimated,
                estimated ? "Prorated from the monthly total (daily figures weren't recorded then)" : null);
    }

    long ledgerSum(String orgId, Range r, String field) {
        var agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("orgId").is(orgId).and("day").gte(r.from().toString()).lte(r.to().toString())),
                Aggregation.group().sum(field).as("n"));
        Document d = mongo.aggregate(agg, "org_usage_daily", Document.class).getUniqueMappedResult();
        return d != null && d.get("n") instanceof Number n ? n.longValue() : 0L;
    }

    private long legacyExact(BillingMetric metric, String orgId, Range r) {
        return switch (metric) {
            case ESIGN_DOCS -> mongo.count(new Query(Criteria.where("orgId").is(orgId)
                    .and("sentAt").gte(r.startTime()).lt(r.endExclusive())), "esign_documents");
            case API_CALLS -> mongo.count(new Query(Criteria.where("orgId").is(orgId)
                    .and("calledAt").gte(r.startTime()).lt(r.endExclusive())), "api_key_usage_logs");
            default -> 0L;
        };
    }

    record Legacy(long value, boolean estimated) {}

    /**
     * Pre-ledger days from monthly totals. For each month the range touches: the month's total minus
     * what the ledger holds for it, spread over the month's pre-ledger days, times the days in range.
     */
    Legacy legacyMonthly(String orgId, Range r, String ledgerField, String monthlyField, LocalDate start) {
        long total = 0;
        boolean estimated = false;
        for (YearMonth ym = YearMonth.from(r.from()); !ym.isAfter(YearMonth.from(r.to())); ym = ym.plusMonths(1)) {
            LocalDate monthStart = ym.atDay(1), monthEnd = ym.atEndOfMonth();
            // Pre-ledger days of this month.
            LocalDate preEnd = start != null && start.isBefore(monthEnd.plusDays(1)) ? start.minusDays(1) : monthEnd;
            if (preEnd.isBefore(monthStart)) continue;
            long preDays = ChronoUnit.DAYS.between(monthStart, preEnd) + 1;

            long monthTotal = monthlyCounter(orgId, ym, monthlyField);
            if (start != null && !start.isAfter(monthEnd)) {
                monthTotal -= ledgerSum(orgId, new Range(start.isAfter(monthStart) ? start : monthStart, monthEnd), ledgerField);
            }
            monthTotal = Math.max(0, monthTotal);
            if (monthTotal == 0) continue;

            LocalDate a = r.from().isAfter(monthStart) ? r.from() : monthStart;
            LocalDate b = r.to().isBefore(preEnd) ? r.to() : preEnd;
            if (b.isBefore(a)) continue;
            long overlap = ChronoUnit.DAYS.between(a, b) + 1;
            if (overlap >= preDays) {
                total += monthTotal;
            } else {
                total += BigDecimal.valueOf(monthTotal).multiply(BigDecimal.valueOf(overlap))
                        .divide(BigDecimal.valueOf(preDays), 0, RoundingMode.HALF_UP).longValue();
                estimated = true;
            }
        }
        return new Legacy(total, estimated);
    }

    private long monthlyCounter(String orgId, YearMonth ym, String field) {
        OrgUsage u = mongo.findOne(Query.query(Criteria.where("organizationId").is(orgId)
                .and("year").is(ym.getYear()).and("month").is(ym.getMonthValue())), OrgUsage.class);
        if (u == null) return 0;
        return switch (field) {
            case "docsGenerated" -> u.getDocsGenerated();
            case "smsSent" -> u.getSmsSent();
            default -> 0;
        };
    }

    // ── Peaks ────────────────────────────────────────────────────────────────

    private Measure peak(BillingMetric metric, String orgId, Range ledgerRange, Range legacyRange) {
        String field = metric == BillingMetric.USERS ? "peakUsers" : "peakStorageMb";
        long peak = 0;
        boolean haveLedger = false;
        if (ledgerRange != null) {
            var agg = Aggregation.newAggregation(
                    Aggregation.match(Criteria.where("orgId").is(orgId)
                            .and("day").gte(ledgerRange.from().toString()).lte(ledgerRange.to().toString())),
                    Aggregation.group().max(field).as("n").count().as("rows"));
            Document d = mongo.aggregate(agg, "org_usage_daily", Document.class).getUniqueMappedResult();
            if (d != null && d.get("rows") instanceof Number rows && rows.longValue() > 0) {
                haveLedger = true;
                peak = d.get("n") instanceof Number n ? n.longValue() : 0L;
            }
        }
        boolean estimated = legacyRange != null || !haveLedger;
        if (estimated) peak = Math.max(peak, current(metric, orgId));
        BigDecimal qty = metric == BillingMetric.STORAGE_GB
                ? BigDecimal.valueOf(peak).divide(BigDecimal.valueOf(1024), 2, RoundingMode.CEILING)
                : BigDecimal.valueOf(peak);
        return new Measure(metric, qty, estimated,
                estimated ? "Today's value used (daily peaks weren't recorded for the whole period)" : null);
    }

    private long current(BillingMetric metric, String orgId) {
        if (metric == BillingMetric.USERS) {
            return mongo.count(new Query(Criteria.where("organizationId").is(orgId).and("active").is(true)), "users");
        }
        return (long) Math.ceil(fileUsage.sumActiveMb(orgId));
    }
}
