package com.braify.feature.quota.model;

import com.braify.shared.SubscriptionPlan;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/**
 * Stores the quota limits that apply to one organisation.
 * Written by QuotaService.resetToDefaults() when a plan is assigned,
 * and can be further overridden by a Platform Admin.
 *
 * All limit fields use -1 to represent "unlimited".
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "org_quota_configs")
public class OrgQuotaConfig {

    @Id
    private String id;

    @Indexed(unique = true)
    private String organizationId;

    /** Max active users allowed in the org (-1 = unlimited). */
    @Builder.Default
    private int maxUsers = SubscriptionPlan.FREE.defaultMaxUsers;

    /**
     * PDFs generated per calendar month (-1 = unlimited). When {@link #maxEsignPerMonth} is null
     * (configs from before separate e-sign limits, and the legacy Pro plan) this is one shared
     * pool for PDFs + e-sign sends.
     */
    @Builder.Default
    private int maxDocsPerMonth = SubscriptionPlan.FREE.defaultMaxDocsPerMonth;

    /** Max total storage in MB (-1 = unlimited). */
    @Builder.Default
    private long maxStorageMb = SubscriptionPlan.FREE.defaultMaxStorageMb;

    /** Max API calls per calendar month (-1 = unlimited). */
    @Builder.Default
    private int maxApiCallsPerMonth = SubscriptionPlan.FREE.defaultMaxApiCallsPerMonth;

    /**
     * True once a Platform Admin set custom limits. Automatic plan changes (Stripe, trial) then
     * only RAISE limits to the new plan's defaults and never lower the custom values.
     */
    private boolean overridden;

    /**
     * Max SMS per month (-1 = unlimited). Null on configs written before SMS limits existed —
     * {@code QuotaService.smsLimit} then uses the Professional default.
     */
    private Integer maxSmsPerMonth;

    /** E-sign documents per calendar month (-1 = unlimited); null = shares {@link #maxDocsPerMonth}. */
    private Integer maxEsignPerMonth;

    /** Emails per month included in the plan (-1 / null = unlimited). Tracked and alerted, never blocks. */
    private Integer maxEmailsPerMonth;

    /** Users included in the price (null = same as {@link #maxUsers}); extra users are billed. */
    private Integer includedUsers;

    /**
     * Usage above the allowances (PDFs, e-sign, API calls, storage) continues and is billed from
     * the price list, up to allowance × {@link #overageCapFactor}.
     */
    private boolean allowOverage;

    /** Safety cap for overage as a multiple of the allowance (null = plan default; 0 = no cap). */
    private Integer overageCapFactor;

    @CreatedBy
    private String createdBy;

    /** Email of the Platform Admin who last modified this config. */
    private String updatedBy;

    @LastModifiedDate
    private LocalDateTime updatedAt;
}
