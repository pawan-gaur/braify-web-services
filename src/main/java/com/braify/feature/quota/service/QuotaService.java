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
    private final com.braify.feature.emaillog.service.EmailCounts emailCounts;
    /** Daily billing ledger: mirrors every counter increment below (best-effort). */
    private final com.braify.feature.invoicing.service.UsageLedger usageLedger;
    /** 80% / 100% allowance alerts to Org Admins. */
    private final UsageAlertService usageAlerts;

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
        config.setMaxEsignPerMonth(plan.defaultMaxEsignPerMonth);
        config.setMaxEmailsPerMonth(plan.defaultMaxEmailsPerMonth);
        config.setIncludedUsers(plan.includedUsers);
        config.setAllowOverage(plan.overage);
        config.setOverageCapFactor(null);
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
        if (plan.defaultMaxEsignPerMonth != null) {
            // Separate e-sign allowance; a config still on the shared pool takes the plan's value.
            config.setMaxEsignPerMonth(config.getMaxEsignPerMonth() == null ? plan.defaultMaxEsignPerMonth
                    : (int) atLeast(config.getMaxEsignPerMonth(), plan.defaultMaxEsignPerMonth));
        }
        config.setMaxEmailsPerMonth((int) atLeast(emailLimit(config), plan.defaultMaxEmailsPerMonth));
        config.setIncludedUsers((int) atLeast(includedUsers(config), plan.includedUsers));
        config.setAllowOverage(plan.overage);   // billing model follows the plan
        config.setUpdatedBy("plan-change (override kept)");
        quotaConfigRepo.save(config);
        log.info("Plan '{}' applied to org '{}' keeping its custom quota override", plan, orgId);
    }

    /** Monthly SMS allowance; configs from before SMS limits existed get the Professional default. */
    public static int smsLimit(OrgQuotaConfig cfg) {
        return cfg.getMaxSmsPerMonth() != null ? cfg.getMaxSmsPerMonth() : SubscriptionPlan.PROFESSIONAL.defaultMaxSmsPerMonth;
    }

    /** Emails included per month (-1 = unlimited; configs from before email allowances: unlimited). */
    public static int emailLimit(OrgQuotaConfig cfg) {
        return cfg.getMaxEmailsPerMonth() != null ? cfg.getMaxEmailsPerMonth() : -1;
    }

    /** Users included in the price (defaults to the user limit). */
    public static int includedUsers(OrgQuotaConfig cfg) {
        return cfg.getIncludedUsers() != null ? cfg.getIncludedUsers() : cfg.getMaxUsers();
    }

    /** PDFs and e-sign sends share {@code maxDocsPerMonth} (legacy configs and the legacy Pro plan). */
    public static boolean sharedDocsPool(OrgQuotaConfig cfg) {
        return cfg.getMaxEsignPerMonth() == null;
    }

    /**
     * Hard stop for a metered allowance (-1 = none). Without overage it is the allowance itself.
     * With overage, usage continues to allowance × cap factor (default
     * {@link SubscriptionPlan#OVERAGE_CAP_FACTOR}; 0 = no cap); an allowance of 0 (Pay as you go)
     * has no cap.
     */
    public static long ceiling(long allowance, OrgQuotaConfig cfg) {
        if (allowance == -1) return -1;
        if (!cfg.isAllowOverage()) return allowance;
        int factor = cfg.getOverageCapFactor() != null ? cfg.getOverageCapFactor() : SubscriptionPlan.OVERAGE_CAP_FACTOR;
        if (factor <= 0 || allowance == 0) return -1;
        return allowance * factor;
    }

    /** Storage limit enforced on upload (MB, -1 = unlimited) — the allowance, or the overage cap. */
    public static long storageCeilingMb(OrgQuotaConfig cfg) {
        return ceiling(cfg.getMaxStorageMb(), cfg);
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
        if (req.getMaxEsignPerMonth() != null) config.setMaxEsignPerMonth(req.getMaxEsignPerMonth());
        if (req.getMaxEmailsPerMonth() != null) config.setMaxEmailsPerMonth(req.getMaxEmailsPerMonth());
        if (req.getIncludedUsers() != null) config.setIncludedUsers(req.getIncludedUsers());
        if (req.getAllowOverage() != null) config.setAllowOverage(req.getAllowOverage());
        if (req.getOverageCapFactor() != null) {
            if (req.getOverageCapFactor() < 0 || req.getOverageCapFactor() > 100) {
                throw new IllegalArgumentException("Overage cap must be between 0 (no cap) and 100× the allowance");
            }
            config.setOverageCapFactor(req.getOverageCapFactor());
        }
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
     * Atomically checks and counts one generated PDF. Call this BEFORE generating a PDF.
     *
     * @throws QuotaExceededException at the monthly PDF limit (or the overage safety cap).
     */
    public void checkAndIncrementDocs(String orgId) {
        if (orgId == null) return;
        OrgQuotaConfig cfg = getConfig(orgId);
        if (sharedDocsPool(cfg)) { incrementDocsPool(orgId, "docsGenerated", cfg); return; }
        consume(orgId, cfg, "docsGenerated", cfg.getMaxDocsPerMonth(), "Monthly PDFs", "pdfs", "PDFs");
    }

    /**
     * Legacy shared pool: PDFs and e-sign sends together under {@code maxDocsPerMonth}. The limit
     * check and the increment are one conditional findAndModify
     * ({@code $expr: docsGenerated + esignSent < max}), so parallel requests can't overshoot.
     */
    private void incrementDocsPool(String orgId, String field, OrgQuotaConfig cfg) {
        long max = ceiling(cfg.getMaxDocsPerMonth(), cfg);
        OrgUsage u = max == -1 ? incrementField(orgId, field) : incrementIfBelow(orgId, field, max, "docsGenerated", "esignSent");
        if (u == null) {
            OrgUsage current = getCurrentUsage(orgId);
            throw new QuotaExceededException("Monthly documents", max, current.getDocsGenerated() + current.getEsignSent());
        }
        usageAlerts.check(orgId, "docs", "documents", u.getDocsGenerated() + u.getEsignSent(), cfg.getMaxDocsPerMonth(), cfg.isAllowOverage());
    }

    /**
     * Counts one unit of {@code field} if under its hard stop ({@link #ceiling}); alerts at 80% / 100%
     * of the allowance.
     *
     * @throws QuotaExceededException at the hard stop
     */
    private void consume(String orgId, OrgQuotaConfig cfg, String field, long allowance, String quotaType, String alertKey, String label) {
        long max = ceiling(allowance, cfg);
        OrgUsage u = max == -1 ? incrementField(orgId, field) : incrementIfBelow(orgId, field, max, field);
        if (u == null) throw new QuotaExceededException(quotaType, max, max);
        usageAlerts.check(orgId, alertKey, label, counter(u, field), allowance, cfg.isAllowOverage());
    }

    private static long counter(OrgUsage u, String field) {
        return switch (field) {
            case "docsGenerated" -> u.getDocsGenerated();
            case "esignSent"     -> u.getEsignSent();
            case "apiCalls"      -> u.getApiCalls();
            case "smsSent"       -> u.getSmsSent();
            default -> 0;
        };
    }

    /**
     * Atomically increments {@code field} on this month's usage row only while the sum of
     * {@code countedFields} is below {@code limit}. Returns the updated row, or null (nothing
     * changed) at the limit.
     */
    OrgUsage incrementIfBelow(String orgId, String field, long limit, String... countedFields) {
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
        if (updated != null) usageLedger.recordQuotaIncrement(orgId, field, 1);
        return updated;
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
        OrgUsage current = getCurrentUsage(orgId);
        if (sharedDocsPool(cfg)) {
            requireCapacity(ceiling(cfg.getMaxDocsPerMonth(), cfg), current.getDocsGenerated() + current.getEsignSent(), count, "Monthly documents");
        } else {
            requireCapacity(ceiling(cfg.getMaxEsignPerMonth(), cfg), current.getEsignSent(), count, "Monthly e-sign documents");
        }
    }

    /** Pre-flight check for bulk PDF generation (advisory, like {@link #checkEsignBulkCapacity}). */
    public void checkPdfBulkCapacity(String orgId, int count) {
        if (orgId == null || count <= 0) return;
        OrgQuotaConfig cfg = getConfig(orgId);
        OrgUsage current = getCurrentUsage(orgId);
        if (sharedDocsPool(cfg)) {
            requireCapacity(ceiling(cfg.getMaxDocsPerMonth(), cfg), current.getDocsGenerated() + current.getEsignSent(), count, "Monthly documents");
        } else {
            requireCapacity(ceiling(cfg.getMaxDocsPerMonth(), cfg), current.getDocsGenerated(), count, "Monthly PDFs");
        }
    }

    private static void requireCapacity(long max, long used, int count, String quotaType) {
        if (max == -1) return;
        long remaining = Math.max(0, max - used);
        if (remaining < count) {
            throw new QuotaExceededException(quotaType + " (bulk send — need " + count + ", have " + remaining + " remaining)", max, used);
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
        OrgQuotaConfig cfg = getConfig(orgId);
        if (sharedDocsPool(cfg)) { incrementDocsPool(orgId, "esignSent", cfg); return; }
        consume(orgId, cfg, "esignSent", cfg.getMaxEsignPerMonth(), "Monthly e-sign documents", "esign", "e-sign documents");
    }

    /**
     * Counts one external API call if the org is under its monthly allowance (atomic).
     *
     * @return {@code null} when the call is allowed (and counted), otherwise a user-facing message
     */
    public String tryConsumeApiCall(String orgId) {
        OrgQuotaConfig cfg = getConfig(orgId);
        int allowance = cfg.getMaxApiCallsPerMonth();
        long max = ceiling(allowance, cfg);
        OrgUsage u = max == -1 ? incrementField(orgId, "apiCalls") : incrementIfBelow(orgId, "apiCalls", max, "apiCalls");
        if (u == null) {
            return cfg.isAllowOverage()
                    ? "Monthly API call safety cap reached (" + max + "). Contact support to raise it."
                    : "Monthly API call limit reached (" + max + "/" + max + "). Upgrade your plan for more.";
        }
        usageAlerts.check(orgId, "api", "API calls", u.getApiCalls(), allowance, cfg.isAllowOverage());
        return null;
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
        return incrementIfBelow(orgId, "smsSent", limit, "smsSent") != null;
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
        long refunded = mongoTemplate.updateFirst(Query.query(Criteria.where("organizationId").is(orgId)
                        .and("year").is(now.getYear()).and("month").is(now.getMonthValue()).and("smsSent").gt(0)),
                new Update().inc("smsSent", -1), OrgUsage.class).getModifiedCount();
        if (refunded > 0) usageLedger.recordQuotaIncrement(orgId, "smsSent", -1);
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
        long limit = ceiling(getConfig(orgId).getMaxApiCallsPerMonth(), getConfig(orgId));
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
                .maxEsignPerMonth(cfg.getMaxEsignPerMonth())
                .maxEmailsPerMonth(emailLimit(cfg))
                .includedUsers(includedUsers(cfg))
                .allowOverage(cfg.isAllowOverage())
                .overageCapFactor(cfg.getOverageCapFactor() != null ? cfg.getOverageCapFactor() : SubscriptionPlan.OVERAGE_CAP_FACTOR)
                .overridden(cfg.isOverridden())
                .currentUsers(users)
                .currentDocsThisMonth(usage.getDocsGenerated())
                .currentEsignThisMonth(usage.getEsignSent())
                .currentStorageMb(activeStorageMb(orgId))
                .currentApiCallsThisMonth(usage.getApiCalls())
                .currentEmailsThisMonth(emailsThisMonth(orgId))
                .currentSmsThisMonth(usage.getSmsSent())
                .usersPercent(pct(users, cfg.getMaxUsers()))
                .docsPercent(pct(sharedDocsPool(cfg) ? usage.getDocsGenerated() + usage.getEsignSent() : usage.getDocsGenerated(), cfg.getMaxDocsPerMonth()))
                .esignPercent(sharedDocsPool(cfg) ? -1 : pct(usage.getEsignSent(), cfg.getMaxEsignPerMonth()))
                .emailsPercent(pct(emailsThisMonth(orgId), emailLimit(cfg)))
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

    // ── Email usage (every email sent, from email_logs) ───────────────────────

    private static LocalDateTime monthStart() {
        return LocalDate.now().withDayOfMonth(1).atStartOfDay();
    }

    /**
     * Emails sent this month by one org: every delivered address (To and each CC) across bulk
     * campaigns, e-sign, template / API sends and system mail. Used to count only bulk recipients.
     */
    public long emailsThisMonth(String orgId) {
        if (orgId == null) return 0L;
        return emailCounts.sentSince(orgId, monthStart());
    }

    /** Emails sent this month grouped by org → {orgId: total}. */
    private Map<String, Long> emailsThisMonthByOrg() {
        return emailCounts.sentByOrgSince(monthStart());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /** Atomically upserts the current month's usage record and increments a field. */
    private OrgUsage incrementField(String orgId, String field) {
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
        OrgUsage updated = mongoTemplate.findAndModify(q, u,
                FindAndModifyOptions.options().upsert(true).returnNew(true),
                OrgUsage.class);
        usageLedger.recordQuotaIncrement(orgId, field, 1);
        return updated;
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
