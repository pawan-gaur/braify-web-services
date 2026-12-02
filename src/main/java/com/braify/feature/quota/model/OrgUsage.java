package com.braify.feature.quota.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

/**
 * Tracks monthly resource consumption for a single organisation.
 * One document per (orgId, year, month) triple — upserted atomically with $inc.
 * Resets naturally each month because a new document is created for the new period.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "org_usage")
@CompoundIndexes({
    @CompoundIndex(name = "org_year_month_unique", def = "{'organizationId':1,'year':1,'month':1}", unique = true)
})
public class OrgUsage {

    @Id
    private String id;

    @Indexed
    private String organizationId;

    /** Calendar year, e.g. 2026 */
    private int year;

    /** Calendar month (1–12) */
    private int month;

    /** Number of PDF generations this month. */
    @Builder.Default
    private long docsGenerated = 0;

    /** Number of e-sign sends this month. */
    @Builder.Default
    private long esignSent = 0;

    /** Approximate storage consumed in MB (updated on template save). */
    @Builder.Default
    private long storageMb = 0;

    /** Number of public API calls this month. */
    @Builder.Default
    private long apiCalls = 0;
    /** SMS messages sent this month (e-sign reminders). Metered, not limited. */
    @Builder.Default
    private long smsSent = 0;

    /** Usage alerts already sent this month, e.g. "esign-80", "pdfs-100" (see UsageAlertService). */
    private java.util.List<String> alertsSent;

    /**
     * Id of the actor whose action first created this month's usage record.
     * Set via {@code $setOnInsert} during the atomic upsert (this doc is never
     * persisted as a full entity, so {@code @CreatedBy} auditing can't apply).
     */
    private String createdBy;
}
