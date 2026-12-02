package com.braify.feature.quota.dto;

import com.braify.shared.SubscriptionPlan;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class QuotaConfigResponse {

    private String           organizationId;
    private String           organizationName;
    private SubscriptionPlan subscriptionPlan;

    // ── Configured limits ─────────────────────────────────────────────────────
    private int  maxUsers;
    private int  maxDocsPerMonth;
    private long maxStorageMb;
    private int  maxApiCallsPerMonth;
    private int  maxSmsPerMonth;
    /** E-sign documents per month; null = PDFs and e-sign share {@code maxDocsPerMonth} (legacy). */
    private Integer maxEsignPerMonth;
    /** Emails per month included (-1 = unlimited). Never blocks sending. */
    private int  maxEmailsPerMonth;
    /** Users included in the price (extra users are billed on Team / Business). */
    private int  includedUsers;
    /** Usage above the allowances continues and is billed (Team, Business, Pay as you go). */
    private boolean allowOverage;
    /** Overage safety cap as a multiple of the allowance (0 = none). */
    private int  overageCapFactor;
    /** True when a Platform Admin set custom limits (kept across automatic plan changes). */
    private boolean overridden;

    // ── Current month usage ───────────────────────────────────────────────────
    private long currentUsers;
    private long currentDocsThisMonth;
    private long currentEsignThisMonth;
    private long currentStorageMb;
    private long currentApiCallsThisMonth;
    private long currentEmailsThisMonth;
    private long currentSmsThisMonth;

    // ── Percentages (0–100, -1 when unlimited) ────────────────────────────────
    private int usersPercent;
    private int docsPercent;
    private int storagePercent;
    private int apiPercent;
    private int esignPercent;
    private int emailsPercent;

    private LocalDateTime updatedAt;
    private String        updatedBy;
}
