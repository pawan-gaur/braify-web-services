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

    private LocalDateTime updatedAt;
    private String        updatedBy;
}
