package com.braify.feature.quota.dto;

import lombok.Data;

@Data
public class QuotaConfigRequest {

    /** Max active users (-1 = unlimited). */
    private int  maxUsers;

    /** PDFs per month (-1 = unlimited); the shared documents pool when the e-sign limit is unset. */
    private int  maxDocsPerMonth;

    /** Max storage in MB (-1 = unlimited). */
    private long maxStorageMb;

    /** Max API calls per month (-1 = unlimited). */
    private int  maxApiCallsPerMonth;

    /** Max SMS per month (-1 = unlimited); null keeps the current value. */
    private Integer maxSmsPerMonth;

    /** E-sign documents per month (-1 = unlimited); null keeps the current value. */
    private Integer maxEsignPerMonth;

    /** Emails per month included (-1 = unlimited); null keeps the current value. */
    private Integer maxEmailsPerMonth;

    /** Users included in the price; null keeps the current value. */
    private Integer includedUsers;

    /** Allow billed usage above the allowances; null keeps the current value. */
    private Boolean allowOverage;

    /** Overage safety cap as a multiple of the allowance (0 = no cap); null keeps the current value. */
    private Integer overageCapFactor;
}
