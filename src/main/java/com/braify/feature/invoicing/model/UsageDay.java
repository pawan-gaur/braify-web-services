package com.braify.feature.invoicing.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * One organisation's usage on one UTC day — the billing ledger. Counters are incremented alongside
 * the monthly quota counters (same events); peaks are refreshed hourly. Emails aren't stored here:
 * they are counted from {@code email_logs}, which already has a row per delivered address.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "org_usage_daily")
@CompoundIndex(name = "uniq_org_day", def = "{'orgId': 1, 'day': 1}", unique = true)
public class UsageDay {
    @Id
    private String id;
    private String orgId;
    /** yyyy-MM-dd (UTC). */
    private String day;

    private long pdfs;
    private long esign;
    private long sms;
    private long apiCalls;

    /** Highest active-user count seen that day. */
    private long peakUsers;
    /** Highest storage in use (MB) seen that day. */
    private long peakStorageMb;
}
