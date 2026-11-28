package com.braify.feature.organization.service;

import com.braify.feature.organization.dto.OrgFeaturesResponse;
import com.braify.feature.organization.dto.OrganizationRequest;
import com.braify.feature.organization.dto.SubscriptionRequest;
import com.braify.feature.organization.dto.SubscriptionResponse;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.shared.Feature;
import com.braify.feature.organization.model.Organization;
import com.braify.shared.SubscriptionPlan;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.quota.service.QuotaService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class OrganizationService {

    private final OrganizationRepository orgRepository;
    private final AuditLogService        auditLogService;
    private final QuotaService           quotaService;
    private final com.braify.feature.session.service.SessionService sessionService;
    private final com.braify.feature.billing.service.BillingService billingService;

    // ── CRUD ──────────────────────────────────────────────────────────────────

    public List<Organization> findAll() {
        log.info("Finding all organizations");
        return orgRepository.findSummariesByDeletedFalse();
    }

    public List<Organization> search(String q) {
        if (q == null || q.isBlank()) return findAll();
        return orgRepository.searchByQuery(q.trim());
    }

    public Organization findById(String id) {
        return orgRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("Organization not found: " + id));
    }

    /**
     * Sets the org-wide MFA policy (PLATFORM_ADMIN only). Never touches individual
     * users' MFA enrollment — disabling only suspends the login challenge; existing
     * secrets are preserved and reactivate when the policy is set back to OPTIONAL/REQUIRED.
     */
    public Organization updateMfaPolicy(String id, Organization.MfaPolicy policy, String performedBy) {
        Organization org = findById(id);
        Organization.MfaPolicy old = org.getMfaPolicy();
        org.setMfaPolicy(policy);
        Organization saved = orgRepository.save(org);
        auditLogService.log(id, org.getName(), AuditLog.Action.MFA_POLICY_CHANGED,
                AuditLog.ResourceType.ORGANIZATION, 0,
                Map.of("from", old != null ? old.name() : "null", "to", policy.name()),
                performedBy, id);
        log.info("MFA policy for org '{}' changed {} -> {}", id, old, policy);
        return saved;
    }

    /**
     * Creates a new organisation and logs the action.
     *
     * @param req          request payload
     * @param performedBy  email of the PLATFORM_ADMIN creating the org
     * @param createdById  user ID of the PLATFORM_ADMIN creating the org
     */
    public Organization create(OrganizationRequest req, String performedBy, String createdById) {
        if (orgRepository.existsByCode(req.getCode())) {
            throw new IllegalStateException("Code already taken: " + req.getCode());
        }
        Organization org = Organization.builder()
                .name(req.getName())
                .code(req.getCode())
                .description(req.getDescription())
                .features(Feature.sanitise(req.getFeatures()))
                .active(true)
                .deleted(false)
                .createdBy(createdById)
                .billing(com.braify.feature.billing.model.OrgBilling.builder()
                        .managedBy(com.braify.feature.billing.model.OrgBilling.ManagedBy.MANUAL).status("NONE")
                        .bulkGrandfathered(false).updatedAt(java.time.LocalDateTime.now()).build())   // new org: not grandfathered
                .build();
        Organization saved = orgRepository.save(org);
        log.info("Created organization '{}' with features {}", saved.getName(), saved.getFeatures());

        auditLogService.log(
                saved.getId(), saved.getName(),
                AuditLog.Action.CREATED, AuditLog.ResourceType.ORGANIZATION,
                0,
                saved.getFeatures().isEmpty() ? null
                        : Map.of("features", saved.getFeatures()),
                performedBy,
                saved.getId());   // organizationId = the org itself

        return saved;
    }

    /**
     * Backward-compatible overload (performer email only, no creator ID).
     * Prefer {@link #create(OrganizationRequest, String, String)} when a user context is available.
     */
    public Organization create(OrganizationRequest req, String performedBy) {
        return create(req, performedBy, null);
    }

    /**
     * Backward-compatible overload (no performer) — kept so existing callers still compile.
     * Should migrate to {@link #create(OrganizationRequest, String, String)} when possible.
     */
    public Organization create(OrganizationRequest req) {
        return create(req, "system", null);
    }

    /**
     * Updates an organisation's metadata (and optionally its features) and logs the change.
     *
     * @param performedBy email of the PLATFORM_ADMIN performing the update
     */
    public Organization update(String id, OrganizationRequest req, String performedBy) {
        Organization org = findById(id);

        List<String> oldFeatures = org.getFeatures() != null ? List.copyOf(org.getFeatures()) : List.of();

        org.setName(req.getName());
        org.setDescription(req.getDescription());
        if (req.getFeatures() != null) {
            org.setFeatures(Feature.sanitise(req.getFeatures()));
        }
        // Suspend / reactivate (the toggle used to be dropped). Saving evicts the auth caches.
        boolean suspended = false;
        Boolean wasActive = org.isActive();
        if (req.getActive() != null && !req.getActive().equals(wasActive)) {
            org.setActive(req.getActive());
            suspended = !req.getActive();
        }
        Organization saved = orgRepository.save(org);
        if (suspended) {
            int ended = sessionService.revokeAllForOrg(saved.getId(), "Organisation deactivated");
            log.info("Organisation '{}' deactivated — {} session(s) ended", saved.getName(), ended);
        }
        log.info("Updated organization '{}', features now {}", saved.getName(), saved.getFeatures());

        List<String> newFeatures = saved.getFeatures() != null ? saved.getFeatures() : List.of();
        boolean featuresChanged = !oldFeatures.equals(newFeatures);

        Map<String, Object> changes = new java.util.HashMap<>();
        if (featuresChanged) changes.put("features", Map.of("from", oldFeatures, "to", newFeatures));
        if (req.getActive() != null && !req.getActive().equals(wasActive))
            changes.put("active", Map.of("from", wasActive, "to", req.getActive()));
        auditLogService.log(
                saved.getId(), saved.getName(),
                req.getActive() != null && !req.getActive().equals(wasActive)
                        ? (req.getActive() ? AuditLog.Action.ACTIVATED : AuditLog.Action.DEACTIVATED)
                        : AuditLog.Action.UPDATED,
                AuditLog.ResourceType.ORGANIZATION,
                0,
                changes.isEmpty() ? null : changes,
                performedBy,
                saved.getId());

        return saved;
    }

    /** Backward-compatible overload — kept so existing callers still compile. */
    public Organization update(String id, OrganizationRequest req) {
        return update(id, req, "system");
    }

    /**
     * Soft delete that actually takes effect: sign-in, sessions, API keys, webhooks and scheduled
     * sends stop (all check {@code OrgFeatureAccessService.orgUsable}), and a live Stripe
     * subscription is cancelled. Data is kept.
     */
    public void delete(String id) {
        Organization org = findById(id);
        boolean cancelled = billingService.cancelForDeletedOrg(org);
        org.setDeleted(true);
        org.setDeletedAt(LocalDateTime.now());
        orgRepository.save(org);
        int ended = sessionService.revokeAllForOrg(org.getId(), "Organisation deleted");
        log.info("Soft-deleted organization '{}' — {} session(s) ended{}", org.getName(), ended,
                cancelled ? ", Stripe subscription cancelled" : "");
    }

    // ── Feature management ────────────────────────────────────────────────────

    /**
     * Returns the current feature list for a single organisation.
     * Used by GET /api/organizations/{id}/features.
     */
    public OrgFeaturesResponse getFeatures(String id) {
        Organization org = findById(id);
        return OrgFeaturesResponse.builder()
                .organizationId(org.getId())
                .organizationName(org.getName())
                .features(org.getFeatures() != null ? org.getFeatures() : List.of())
                .build();
    }

    /**
     * Replaces the feature list for an organisation and writes an audit log entry.
     *
     * @param id          organisation ID
     * @param rawFeatures raw feature key list (unknown keys are stripped by {@link Feature#sanitise})
     * @param performedBy email of the PLATFORM_ADMIN performing the change
     */
    public OrgFeaturesResponse updateFeatures(String id, List<String> rawFeatures, String performedBy) {
        Organization org = findById(id);
        List<String> oldFeatures = org.getFeatures() != null ? List.copyOf(org.getFeatures()) : List.of();

        List<String> sanitised = Feature.sanitise(rawFeatures);
        org.setFeatures(sanitised);
        orgRepository.save(org);
        log.info("Updated features for org '{}': {}", org.getName(), sanitised);

        auditLogService.log(
                org.getId(), org.getName(),
                AuditLog.Action.FEATURES_UPDATED, AuditLog.ResourceType.ORGANIZATION,
                0,
                Map.of("features", Map.of("from", oldFeatures, "to", sanitised)),
                performedBy,
                org.getId());   // organizationId = the org itself

        return OrgFeaturesResponse.builder()
                .organizationId(org.getId())
                .organizationName(org.getName())
                .features(sanitised)
                .build();
    }

    /** Backward-compatible overload — kept so existing callers still compile. */
    public OrgFeaturesResponse updateFeatures(String id, List<String> rawFeatures) {
        return updateFeatures(id, rawFeatures, "system");
    }

    // ── Subscription management ───────────────────────────────────────────────

    public SubscriptionResponse getSubscription(String id) {
        Organization org = findById(id);
        SubscriptionPlan plan = org.getSubscriptionPlan() != null
                ? org.getSubscriptionPlan() : SubscriptionPlan.FREE;
        return toSubscriptionResponse(org, plan);
    }

    /**
     * Assigns a subscription plan to an organisation and resets its quota config
     * to the plan's default limits.  Platform Admin may override individual limits
     * afterwards via PUT /api/organizations/{id}/quota/config.
     */
    public SubscriptionResponse assignSubscription(String id,
                                                   SubscriptionRequest req,
                                                   String performedBy) {
        Organization org = findById(id);
        SubscriptionPlan oldPlan = org.getSubscriptionPlan() != null
                ? org.getSubscriptionPlan() : SubscriptionPlan.FREE;

        SubscriptionPlan newPlan;
        try {
            newPlan = SubscriptionPlan.valueOf(req.getSubscriptionPlan().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown subscription plan: " + req.getSubscriptionPlan());
        }

        // A paying Stripe customer: a manual change here would keep charging them and make later
        // Stripe changes (cancel / downgrade) be ignored. Change or cancel it in Stripe instead.
        if (com.braify.feature.billing.service.BillingService.hasLiveStripeSubscription(org)) {
            throw new IllegalStateException("This organisation pays through Stripe (subscription "
                    + org.getBilling().getSubscriptionId() + "). Change or cancel the plan in the Stripe "
                    + "dashboard; Braify updates automatically.");
        }

        org.setSubscriptionPlan(newPlan);
        // A Platform Admin's choice wins over automation: stop trial expiry / Stripe plan changes.
        var billing = org.getBilling();
        if (billing == null) {
            billing = com.braify.feature.billing.model.OrgBilling.builder().status("NONE").bulkGrandfathered(true).build();   // predates billing
            org.setBilling(billing);
        }
        billing.setManagedBy(com.braify.feature.billing.model.OrgBilling.ManagedBy.MANUAL);
        billing.setTrialEndsAt(null);
        billing.setTrialReminderSent(false);
        billing.setUpdatedAt(LocalDateTime.now());
        org.setPlanAssignedAt(LocalDateTime.now());
        org.setPlanAssignedBy(performedBy);
        org.setPlanExpiresAt(req.getPlanExpiresAt());
        orgRepository.save(org);

        // Reset quota config to new plan defaults
        quotaService.resetToDefaults(org.getId(), newPlan);

        log.info("Assigned plan '{}' to org '{}' (was '{}')", newPlan, org.getName(), oldPlan);

        auditLogService.log(
                org.getId(), org.getName(),
                AuditLog.Action.SUBSCRIPTION_CHANGED, AuditLog.ResourceType.ORGANIZATION,
                0,
                Map.of("from", oldPlan.name(), "to", newPlan.name()),
                performedBy,
                org.getId());

        return toSubscriptionResponse(org, newPlan);
    }

    private SubscriptionResponse toSubscriptionResponse(Organization org, SubscriptionPlan plan) {
        return SubscriptionResponse.builder()
                .organizationId(org.getId())
                .organizationName(org.getName())
                .subscriptionPlan(plan)
                .planLabel(plan.label)
                .planAssignedAt(org.getPlanAssignedAt())
                .planAssignedBy(org.getPlanAssignedBy())
                .planExpiresAt(org.getPlanExpiresAt())
                .billingManagedBy(org.getBilling() != null && org.getBilling().getManagedBy() != null
                        ? org.getBilling().getManagedBy().name() : null)
                .billingStatus(org.getBilling() != null ? org.getBilling().getStatus() : null)
                .stripeSubscriptionId(org.getBilling() != null ? org.getBilling().getSubscriptionId() : null)
                .defaultMaxUsers(plan.defaultMaxUsers)
                .defaultMaxDocsPerMonth(plan.defaultMaxDocsPerMonth)
                .defaultMaxStorageMb(plan.defaultMaxStorageMb)
                .defaultMaxApiCallsPerMonth(plan.defaultMaxApiCallsPerMonth)
                .build();
    }
}
