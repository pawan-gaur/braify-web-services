package com.braify.feature.quota.service;

import com.braify.feature.organization.model.Organization;
import com.braify.feature.quota.dto.OrgUsageSummary;
import com.braify.feature.quota.dto.QuotaConfigRequest;
import com.braify.feature.quota.dto.QuotaConfigResponse;
import com.braify.feature.quota.dto.UsageResponse;
import com.braify.feature.quota.exception.QuotaExceededException;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.quota.model.OrgUsage;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SubscriptionPlan;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.feature.quota.repository.OrgQuotaConfigRepository;
import com.braify.feature.quota.repository.OrgUsageRepository;
import com.braify.feature.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class QuotaService {

    private final OrgQuotaConfigRepository quotaConfigRepo;
    private final OrgUsageRepository       usageRepo;
    private final AppUserRepository        userRepo;
    private final OrganizationRepository   orgRepo;
    private final MongoTemplate            mongoTemplate;
    private final AuditorAware<String>     auditorAware;
    private final com.braify.feature.fileupload.repository.OrgFileUsageRepository fileUsageRepository;

    /** Current actor for audit fields on upserted usage docs (userId, "api-key:…", or "system"). */
    private String currentActor() {
        return auditorAware.getCurrentAuditor().orElse("system");
    }

    // ── Plan defaults ─────────────────────────────────────────────────────────

    /**
     * Platform Admin assigns a plan: limits become the plan's defaults and any custom
     * override is cleared (the admin chose the plan explicitly).
     */
    public void resetToDefaults(String orgId, SubscriptionPlan plan) {
        OrgQuotaConfig config = quotaConfigRepo.findByOrganizationId(orgId)
                .orElseGet(() -> OrgQuotaConfig.builder().organizationId(orgId).build());
        config.setMaxUsers(plan.defaultMaxUsers);
        config.setMaxDocsPerMonth(plan.defaultMaxDocsPerMonth);
        config.setMaxStorageMb(plan.defaultMaxStorageMb);
        config.setMaxApiCallsPerMonth(plan.defaultMaxApiCallsPerMonth);
        config.setMaxSmsPerMonth(plan.defaultMaxSmsPerMonth);
        config.setOverridden(false);
        config.setUpdatedBy("plan-assignment");
        quotaConfigRepo.save(config);
        log.info("Reset quota config for org '{}' to plan '{}'", orgId, plan);
    }

    /**
     * Automatic plan change (Stripe subscription, trial start / expiry). Without a Platform Admin
     * override this equals {@link #resetToDefaults}; with one, each custom limit is kept unless
     * the new plan's default is higher (a paying customer never ends up below their plan).
     */
    public void applyPlanDefaults(String orgId, SubscriptionPlan plan) {
        OrgQuotaConfig config = quotaConfigRepo.findByOrganizationId(orgId).orElse(null);
        if (config == null || !config.isOverridden()) { resetToDefaults(orgId, plan); return; }
        config.setMaxUsers((int) atLeast(config.getMaxUsers(), plan.defaultMaxUsers));
        config.setMaxDocsPerMonth((int) atLeast(config.getMaxDocsPerMonth(), plan.defaultMaxDocsPerMonth));
        config.setMaxStorageMb(atLeast(config.getMaxStorageMb(), plan.defaultMaxStorageMb));
        config.setMaxApiCallsPerMonth((int) atLeast(config.getMaxApiCallsPerMonth(), plan.defaultMaxApiCallsPerMonth));
        config.setMaxSmsPerMonth((int) atLeast(smsLimit(config), plan.defaultMaxSmsPerMonth));
        config.setUpdatedBy("plan-change (override kept)");
        quotaConfigRepo.save(config);
        log.info("Plan '{}' applied to org '{}' keeping its custom quota override", plan, orgId);
    }

    /** Monthly SMS allowance; configs from before SMS limits existed get the Professional default. */
    public static int smsLimit(OrgQuotaConfig cfg) {
        return cfg.getMaxSmsPerMonth() != null ? cfg.getMaxSmsPerMonth() : SubscriptionPlan.PROFESSIONAL.defaultMaxSmsPerMonth;
    }

    /** The larger of two limits, where -1 means unlimited. */
    private static long atLeast(long current, long planDefault) {
        if (current == -1 || planDefault == -1) return -1;
        return Math.max(current, planDefault);
    }

    /**
     * Platform Admin override — sets custom limits independently of the plan.
     */
    public OrgQuotaConfig overrideQuota(String orgId, QuotaConfigRequest req, String performedBy) {
        OrgQuotaConfig config = quotaConfigRepo.findByOrganizationId(orgId)
                .orElseGet(() -> OrgQuotaConfig.builder().organizationId(orgId).build());
        config.setMaxUsers(req.getMaxUsers());
        config.setMaxDocsPerMonth(req.getMaxDocsPerMonth());
        config.setMaxStorageMb(req.getMaxStorageMb());
        config.setMaxApiCallsPerMonth(req.getMaxApiCallsPerMonth());
        if (req.getMaxSmsPerMonth() != null) config.setMaxSmsPerMonth(req.getMaxSmsPerMonth());
        config.setOverridden(true);
        config.setUpdatedBy(performedBy);
        return quotaConfigRepo.save(config);
    }

    // ── Enforcement ──────────────────────────────────────────────────────────

    /**
     * Verifies the active user count is below the configured limit.
     * Call this BEFORE creating a new user.
     *
     * @throws QuotaExceededException if the user limit has been reached.
     */
    public void checkUserCount(String orgId) {
        if (orgId == null) return; // PLATFORM_ADMIN users have no orgId
        OrgQuotaConfig cfg = getConfig(orgId);
        if (cfg.getMaxUsers() == -1) return; // unlimited

        long current = userRepo.countByOrganizationIdAndActiveTrue(orgId);
        if (current >= cfg.getMaxUsers()) {
            throw new QuotaExceededException("Users", cfg.getMaxUsers(), current);
        }
    }

    /**
     * Atomically checks and increments the monthly document counter.
     * Call this BEFORE generating a PDF.
     *
     * @throws QuotaExceededException if the monthly document limit has been reached.
     */
    public void checkAndIncrementDocs(String orgId) {
        if (orgId == null) return;
        incrementDocsPool(orgId, "docsGenerated");
    }

    /**
     * Docs and e-sign sends share {@code maxDocsPerMonth}. The limit check and the increment are
     * one conditional findAndModify ({@code $expr: docsGenerated + esignSent < max}), so parallel
     * requests can't overshoot the limit.
     */
    private void incrementDocsPool(String orgId, String field) {
        int max = getConfig(orgId).getMaxDocsPerMonth();
        if (max == -1) { incrementField(orgId, field); return; }
        if (!incrementIfBelow(orgId, field, max, "docsGenerated", "esignSent")) {
            OrgUsage current = getCurrentUsage(orgId);
            throw new QuotaExceededException("Monthly documents", max, current.getDocsGenerated() + current.getEsignSent());
        }
    }

    /**
     * Atomically increments {@code field} on this month's usage row only while the sum of
     * {@code countedFields} is below {@code limit}. Returns false (nothing changed) at the limit.
     */
    boolean incrementIfBelow(String orgId, String field, long limit, String... countedFields) {
        LocalDate now = LocalDate.now();
        ensureUsageRow(orgId, now);
        List<Object> addends = new ArrayList<>();
        for (String f : countedFields) addends.add(new org.bson.Document("$ifNull", List.of("$" + f, 0)));
        org.bson.Document filter = new org.bson.Document("organizationId", orgId)
                .append("year", now.getYear())
                .append("month", now.getMonthValue())
                .append("$expr", new org.bson.Document("$lt", List.of(new org.bson.Document("$add", addends), limit)));
        OrgUsage updated = mongoTemplate.findAndModify(new org.springframework.data.mongodb.core.query.BasicQuery(filter),
                new Update().inc(field, 1), FindAndModifyOptions.options().returnNew(true), OrgUsage.class);
        return updated != null;
    }

    /** Creates this month's usage row if missing (idempotent; the unique index stops duplicates). */
    private void ensureUsageRow(String orgId, LocalDate now) {
        Query q = Query.query(Criteria.where("organizationId").is(orgId)
                .and("year").is(now.getYear()).and("month").is(now.getMonthValue()));
        Update u = new Update()
                .setOnInsert("organizationId", orgId)
                .setOnInsert("year", now.getYear())
                .setOnInsert("month", now.getMonthValue())
                .setOnInsert("createdBy", currentActor());
        try {
            mongoTemplate.upsert(q, u, OrgUsage.class);
        } catch (org.springframework.dao.DuplicateKeyException ignored) {
            // a parallel request created it first
        }
    }

    /**
     * Pre-flight check for bulk e-sign operations: verifies that the org has
     * enough remaining quota for {@code count} additional documents WITHOUT
     * incrementing the counter.  Call this at the start of a bulk request so
     * the operation can fail fast — before any documents are created — rather
     * than discovering a quota problem halfway through.
     *
     * <p>Note: this check is advisory (no lock is held between the check and
     * the per-row increments), so a small over-run is theoretically possible
     * under concurrent load.  The per-row {@link #checkAndIncrementEsign}
     * calls remain the authoritative enforcement point.</p>
     *
     * @param orgId org to check
     * @param count number of documents the caller intends to send
     * @throws QuotaExceededException if remaining capacity is less than {@code count}
     */
    public void checkEsignBulkCapacity(String orgId, int count) {
        if (orgId == null || count <= 0) return;
        OrgQuotaConfig cfg = getConfig(orgId);
        if (cfg.getMaxDocsPerMonth() == -1) return; // unlimited
        OrgUsage current = getCurrentUsage(orgId);
        long used      = current.getDocsGenerated() + current.getEsignSent();
        long remaining = cfg.getMaxDocsPerMonth() - used;
        if (remaining < count) {
            throw new QuotaExceededException(
                    "Monthly documents (bulk send — need " + count + ", have " + remaining + " remaining)",
                    cfg.getMaxDocsPerMonth(), used);
        }
    }

    /**
     * Atomically checks and increments the monthly e-sign send counter.
     * Call this BEFORE sending an e-sign document.
     *
     * @throws QuotaExceededException if the monthly document limit has been reached.
     */
    public void checkAndIncrementEsign(String orgId) {
        if (orgId == null) return;
        incrementDocsPool(orgId, "esignSent");
    }

    /**
     * Counts one external API call if the org is under its monthly allowance (atomic).
     *
     * @return {@code null} when the call is allowed (and counted), otherwise a user-facing message
     */
    public String tryConsumeApiCall(String orgId) {
        int limit = getConfig(orgId).getMaxApiCallsPerMonth();
        if (limit == -1) { incrementField(orgId, "apiCalls"); return null; }
        if (incrementIfBelow(orgId, "apiCalls", limit, "apiCalls")) return null;
        return "Monthly API call limit reached (" + limit + "/" + limit + "). Upgrade your plan for more.";
    }

    /**
     * Counts one SMS if the org is under its monthly SMS allowance (atomic).
     *
     * @return true when the SMS may be sent (and was counted)
     */
    public boolean tryConsumeSms(String orgId) {
        if (orgId == null) return true;
        int limit = smsLimit(getConfig(orgId));
        if (limit == -1) { incrementField(orgId, "smsSent"); return true; }
        return incrementIfBelow(orgId, "smsSent", limit, "smsSent");
    }

    /** Fire-and-forget API call counter increment — no enforcement. */
    public void incrementApiCall(String orgId) {
        if (orgId == null) return;
        incrementField(orgId, "apiCalls");
    }

    /** Returns one SMS to the allowance after a send that the provider rejected. */
    public void refundSms(String orgId) {
        if (orgId == null) return;
        LocalDate now = LocalDate.now();
        mongoTemplate.updateFirst(Query.query(Criteria.where("organizationId").is(orgId)
                        .and("year").is(now.getYear()).and("month").is(now.getMonthValue()).and("smsSent").gt(0)),
                new Update().inc("smsSent", -1), OrgUsage.class);
    }

    /**
     * Atomically adds {@code additionalMb} to the current month's storage counter.
     * No enforcement — storage limit is checked before upload in {@code FileService}.
     *
     * @param orgId        the organisation to update
     * @param additionalMb megabytes to add (may be fractional)
     */
    public void incrementStorage(String orgId, double additionalMb) {
        if (orgId == null || additionalMb <= 0) return;
        // Round up to the nearest whole MB so we stay compatible with OrgUsage.storageMb (long)
        long wholeMb = Math.max(1L, Math.round(additionalMb));
        LocalDate now = LocalDate.now();
        Query  q = Query.query(Criteria.where("organizationId").is(orgId)
                .and("year").is(now.getYear())
                .and("month").is(now.getMonthValue()));
        Update u = new Update()
                .setOnInsert("organizationId", orgId)
                .setOnInsert("year",  now.getYear())
                .setOnInsert("month", now.getMonthValue())
                .setOnInsert("createdBy", currentActor())
                .inc("storageMb", wholeMb);
        mongoTemplate.findAndModify(q, u,
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                OrgUsage.class);
    }

    // ── Read ─────────────────────────────────────────────────────────────────

    /**
     * Read-only check of the monthly API-call allowance (-1 = unlimited). Returns a user-facing
     * message when the limit is reached, otherwise {@code null}.
     */
    public String apiCallLimitMessage(String orgId) {
        int limit = getConfig(orgId).getMaxApiCallsPerMonth();
        if (limit == -1) return null;
        long used = getCurrentUsage(orgId).getApiCalls();
        return used >= limit
                ? "Monthly API call limit reached (" + used + "/" + limit + "). Upgrade your plan for more."
                : null;
    }

    public OrgQuotaConfig getConfig(String orgId) {
        return quotaConfigRepo.findByOrganizationId(orgId)
                .orElseGet(() -> {
                    // Lazily initialise with FREE plan defaults if not yet configured
                    OrgQuotaConfig cfg = OrgQuotaConfig.builder().organizationId(orgId).build();
                    return quotaConfigRepo.save(cfg);
                });
    }

    public OrgUsage getCurrentUsage(String orgId) {
        LocalDate now = LocalDate.now();
        return usageRepo.findByOrganizationIdAndYearAndMonth(orgId, now.getYear(), now.getMonthValue())
                .orElseGet(() -> OrgUsage.builder()
                        .organizationId(orgId)
                        .year(now.getYear())
                        .month(now.getMonthValue())
                        .build());
    }

    public QuotaConfigResponse getConfigResponse(String orgId) {
        OrgQuotaConfig cfg     = getConfig(orgId);
        OrgUsage       usage   = getCurrentUsage(orgId);
        Organization   org     = orgRepo.findById(orgId).orElse(null);
        long           users   = userRepo.countByOrganizationIdAndActiveTrue(orgId);

        return QuotaConfigResponse.builder()
                .organizationId(orgId)
                .organizationName(org != null ? org.getName() : orgId)
                .subscriptionPlan(org != null && org.getSubscriptionPlan() != null
                        ? org.getSubscriptionPlan() : SubscriptionPlan.FREE)
                .maxUsers(cfg.getMaxUsers())
                .maxDocsPerMonth(cfg.getMaxDocsPerMonth())
                .maxStorageMb(cfg.getMaxStorageMb())
                .maxApiCallsPerMonth(cfg.getMaxApiCallsPerMonth())
                .maxSmsPerMonth(smsLimit(cfg))
                .overridden(cfg.isOverridden())
                .currentUsers(users)
                .currentDocsThisMonth(usage.getDocsGenerated())
                .currentEsignThisMonth(usage.getEsignSent())
                .currentStorageMb(activeStorageMb(orgId))
                .currentApiCallsThisMonth(usage.getApiCalls())
                .currentEmailsThisMonth(emailsThisMonth(orgId))
                .currentSmsThisMonth(usage.getSmsSent())
                .usersPercent(pct(users, cfg.getMaxUsers()))
                .docsPercent(pct(usage.getDocsGenerated() + usage.getEsignSent(), cfg.getMaxDocsPerMonth()))
                .storagePercent(pct(activeStorageMb(orgId), cfg.getMaxStorageMb()))
                .apiPercent(pct(usage.getApiCalls(), cfg.getMaxApiCallsPerMonth()))
                .updatedAt(cfg.getUpdatedAt())
                .updatedBy(cfg.getUpdatedBy())
                .build();
    }

    public List<UsageResponse> getUsageHistory(String orgId, int months) {
        return usageRepo.findByOrganizationIdOrderByYearDescMonthDesc(
                        orgId, PageRequest.of(0, months))
                .stream()
                .map(u -> UsageResponse.builder()
                        .organizationId(u.getOrganizationId())
                        .year(u.getYear())
                        .month(u.getMonth())
                        .monthLabel(monthLabel(u.getYear(), u.getMonth()))
                        .docsGenerated(u.getDocsGenerated())
                        .esignSent(u.getEsignSent())
                        .storageMb(u.getStorageMb())
                        .apiCalls(u.getApiCalls())
                        .smsSent(u.getSmsSent())
                        .build())
                .collect(Collectors.toList());
    }

    // ── Platform-wide org usage (PLATFORM_ADMIN) ──────────────────────────────

    /**
     * Per-organisation usage snapshot across all non-deleted organisations,
     * for the PLATFORM_ADMIN org-wide usage view.
     */
    public List<OrgUsageSummary> getAllOrgUsage() {
        Map<String, Long> emailsByOrg = emailsThisMonthByOrg();
        List<OrgUsageSummary> out = new ArrayList<>();
        for (Organization org : orgRepo.findByDeletedFalseOrderByNameAsc()) {
            String orgId = org.getId();
            // Read-only: don't lazily persist a config doc just to render the table.
            OrgQuotaConfig cfg = quotaConfigRepo.findByOrganizationId(orgId)
                    .orElseGet(() -> OrgQuotaConfig.builder().organizationId(orgId).build());
            OrgUsage usage = getCurrentUsage(orgId);
            long users = userRepo.countByOrganizationIdAndActiveTrue(orgId);

            out.add(OrgUsageSummary.builder()
                    .organizationId(orgId)
                    .organizationName(org.getName())
                    .plan(org.getSubscriptionPlan() != null ? org.getSubscriptionPlan() : SubscriptionPlan.FREE)
                    .active(org.isActive())
                    .users(users)
                    .docsThisMonth(usage.getDocsGenerated() + usage.getEsignSent())
                    .storageMb(activeStorageMb(orgId))
                    .apiCallsThisMonth(usage.getApiCalls())
                    .emailsThisMonth(emailsByOrg.getOrDefault(orgId, 0L))
                    .maxUsers(cfg.getMaxUsers())
                    .maxDocsPerMonth(cfg.getMaxDocsPerMonth())
                    .maxStorageMb(cfg.getMaxStorageMb())
                    .maxApiCallsPerMonth(cfg.getMaxApiCallsPerMonth())
                    .build());
        }
        return out;
    }

    // ── Email usage (derived from bulk_email_jobs) ────────────────────────────

    private static LocalDateTime monthStart() {
        return LocalDate.now().withDayOfMonth(1).atStartOfDay();
    }

    /** Bulk emails sent this month for one org (sum of sentCount). */
    public long emailsThisMonth(String orgId) {
        if (orgId == null) return 0L;
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("orgId").is(orgId).and("createdAt").gte(monthStart())),
                Aggregation.group().sum("sentCount").as("total"));
        AggregationResults<org.bson.Document> res =
                mongoTemplate.aggregate(agg, "bulk_email_jobs", org.bson.Document.class);
        org.bson.Document d = res.getUniqueMappedResult();
        return d != null && d.get("total") instanceof Number n ? n.longValue() : 0L;
    }

    /** Bulk emails sent this month grouped by org → {orgId: total}. */
    private Map<String, Long> emailsThisMonthByOrg() {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("createdAt").gte(monthStart())),
                Aggregation.group("orgId").sum("sentCount").as("total"));
        AggregationResults<org.bson.Document> res =
                mongoTemplate.aggregate(agg, "bulk_email_jobs", org.bson.Document.class);
        Map<String, Long> map = new HashMap<>();
        for (org.bson.Document d : res.getMappedResults()) {
            Object id = d.get("_id");
            if (id != null) {
                Object total = d.get("total");
                map.put(id.toString(), total instanceof Number n ? n.longValue() : 0L);
            }
        }
        return map;
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Atomically upserts the current month's usage record and increments a field. */
    private void incrementField(String orgId, String field) {
        LocalDate now = LocalDate.now();
        Query  q = Query.query(Criteria.where("organizationId").is(orgId)
                .and("year").is(now.getYear())
                .and("month").is(now.getMonthValue()));
        Update u = new Update()
                .setOnInsert("organizationId", orgId)
                .setOnInsert("year",  now.getYear())
                .setOnInsert("month", now.getMonthValue())
                .setOnInsert("createdBy", currentActor())
                .inc(field, 1);
        mongoTemplate.findAndModify(q, u,
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                OrgUsage.class);
    }

    /** Returns a 0–100 percentage, or -1 when the limit is unlimited (-1). */
    private static int pct(long current, long limit) {
        if (limit == -1) return -1;
        if (limit == 0)  return 100;
        return (int) Math.min(100, (current * 100) / limit);
    }

    private static String monthLabel(int year, int month) {
        return Month.of(month).getDisplayName(TextStyle.SHORT, Locale.ENGLISH)
                + " '" + String.format("%02d", year % 100);
    }

    /**
     * Storage in use: total size of the org's active files — the same figure the upload limit is
     * enforced against (FileService) and the Files page shows. org_usage.storageMb is "MB uploaded
     * this month" (resets monthly, never drops on delete), so it is not shown as storage used.
     */
    public long activeStorageMb(String orgId) {
        return (long) Math.ceil(fileUsageRepository.sumActiveMb(orgId));
    }
}
