package com.braify.feature.billing.service;

import com.braify.feature.billing.UpgradeRequiredException;
import com.braify.feature.billing.model.OrgBilling;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.shared.SubscriptionPlan;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;

/**
 * What an organisation's plan allows. The single place plan-gated features are decided, so the
 * API, the UI ({@code /api/billing/entitlements}) and the pricing page stay consistent.
 */
@Service
@RequiredArgsConstructor
public class PlanAccessService {

    private final OrganizationRepository orgRepository;

    /**
     * Bulk email campaigns and bulk e-sign are Team-level features (Team, Business, Pay as you go,
     * Enterprise and the legacy Pro). Organisations that existed before plan gating
     * ({@code billing.bulkGrandfathered}) keep them on any plan. Platform Admins
     * ({@code orgId == null}) are never gated.
     */
    public boolean bulkEnabled(Organization org) {
        if (org == null) return true;
        if (plan(org).hasTeamFeatures()) return true;
        OrgBilling b = org.getBilling();
        return b == null || b.isBulkGrandfathered();   // null = predates billing (grandfathered)
    }

    /** Sending email from the organisation's own domain: same rule as bulk features. */
    public boolean sendingDomainEnabled(Organization org) {
        return bulkEnabled(org);
    }

    public void requireSendingDomain(String orgId) {
        if (orgId == null) return;
        Organization org = orgRepository.findById(orgId).orElse(null);
        if (!sendingDomainEnabled(org)) {
            throw new UpgradeRequiredException("Sending from your own domain is available on the Team plan and above.");
        }
    }

    private static SubscriptionPlan plan(Organization org) {
        return org.getSubscriptionPlan() != null ? org.getSubscriptionPlan() : SubscriptionPlan.FREE;
    }

    /** Throws {@link UpgradeRequiredException} unless the org may use bulk features. */
    public void requireBulk(String orgId) {
        if (orgId == null) return;   // Platform Admin
        Organization org = orgRepository.findById(orgId).orElse(null);
        if (!bulkEnabled(org)) {
            throw new UpgradeRequiredException(
                    "Bulk sending is available on the Team plan and above. Upgrade to send campaigns and bulk e-sign requests.");
        }
    }

    /** Outgoing webhooks / integrations: same rule as bulk features (paid plan or grandfathered). */
    public boolean webhooksEnabled(Organization org) {
        return bulkEnabled(org);
    }

    /** SMS reminders: same rule as bulk features (paid plan or grandfathered). */
    public boolean smsEnabled(Organization org) {
        return bulkEnabled(org);
    }

    public void requireWebhooks(String orgId) {
        if (orgId == null) return;
        Organization org = orgRepository.findById(orgId).orElse(null);
        if (!webhooksEnabled(org)) {
            throw new UpgradeRequiredException(
                    "Webhooks and integrations (Zapier, Make, your own systems) are available on the Team plan and above.");
        }
    }

    /** Whole days left in a trial (0 when none / ended). */
    public static long trialDaysLeft(Organization org) {
        OrgBilling b = org.getBilling();
        if (b == null || b.getManagedBy() != OrgBilling.ManagedBy.TRIAL || b.getTrialEndsAt() == null) return 0;
        long hours = Duration.between(LocalDateTime.now(), b.getTrialEndsAt()).toHours();
        return hours <= 0 ? 0 : (hours + 23) / 24;
    }
}
