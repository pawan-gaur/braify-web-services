package com.braify.feature.organization.dto;

import com.braify.shared.SubscriptionPlan;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class SubscriptionResponse {

    private String           organizationId;
    private String           organizationName;
    private SubscriptionPlan subscriptionPlan;
    private String           planLabel;
    private LocalDateTime    planAssignedAt;
    private String           planAssignedBy;
    private LocalDateTime    planExpiresAt;
    /** MANUAL / TRIAL / STRIPE (null = predates billing) and the billing status, for the admin view. */
    private String           billingManagedBy;
    private String           billingStatus;
    private String           stripeSubscriptionId;

    /** Default quota limits that ship with the current plan. */
    private int  defaultMaxUsers;
    private int  defaultMaxDocsPerMonth;
    private long defaultMaxStorageMb;
    private int  defaultMaxApiCallsPerMonth;
}
