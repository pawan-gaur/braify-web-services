package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.UsageDay;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Writes the daily billing ledger ({@code org_usage_daily}). Every write is best-effort: a ledger
 * failure is logged and never breaks the send / generation that triggered it.
 *
 * <p>The ledger's start date is recorded once ({@code usage_ledger_meta}) as the day <i>after</i> the
 * first startup, so every ledger day is complete. Days before it are billed from the older monthly
 * totals (see {@link UsageMeter}).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class UsageLedger {

    static final String META = "usage_ledger_meta";
    private static final String META_ID = "ledger";

    /** Quota counter field → ledger field. Only these are mirrored. */
    static final Map<String, String> COUNTERS = Map.of(
            "docsGenerated", "pdfs",
            "esignSent",     "esign",
            "smsSent",       "sms",
            "apiCalls",      "apiCalls");

    private final MongoTemplate mongo;
    private final AtomicReference<LocalDate> startedOn = new AtomicReference<>();

    static String day(LocalDate d) { return d.toString(); }

    private static Query row(String orgId, String day) {
        return Query.query(Criteria.where("orgId").is(orgId).and("day").is(day));
    }

    /** Mirrors a monthly quota increment (field = the quota counter name) into today's row. */
    public void recordQuotaIncrement(String orgId, String quotaField, long delta) {
        String field = COUNTERS.get(quotaField);
        if (orgId == null || field == null || delta == 0) return;
        String today = day(LocalDate.now());
        try {
            if (delta < 0) {
                // Refunds never take the day below zero.
                mongo.updateFirst(Query.query(Criteria.where("orgId").is(orgId).and("day").is(today).and(field).gte(-delta)),
                        new Update().inc(field, delta), UsageDay.class);
                return;
            }
            upsert(row(orgId, today), new Update().inc(field, delta), orgId, today);
        } catch (Exception e) {
            log.warn("Usage ledger: could not record {} for org {}: {}", field, orgId, e.getMessage());
        }
    }

    /** Raises today's peaks (never lowers them). */
    public void recordPeaks(String orgId, LocalDate on, long users, long storageMb) {
        String d = day(on);
        try {
            upsert(row(orgId, d), new Update().max("peakUsers", users).max("peakStorageMb", storageMb), orgId, d);
        } catch (Exception e) {
            log.warn("Usage ledger: could not record peaks for org {}: {}", orgId, e.getMessage());
        }
    }

    private void upsert(Query q, Update u, String orgId, String day) {
        u.setOnInsert("orgId", orgId).setOnInsert("day", day);
        try {
            mongo.upsert(q, u, UsageDay.class);
        } catch (DuplicateKeyException race) {
            mongo.updateFirst(q, u, UsageDay.class);   // a parallel upsert created the row first
        }
    }

    /** First complete ledger day; null until the app has started once with the ledger. */
    public LocalDate startedOn() {
        LocalDate cached = startedOn.get();
        if (cached != null) return cached;
        Document meta = mongo.findById(META_ID, Document.class, META);
        if (meta == null || meta.getString("startedOn") == null) return null;
        LocalDate d = LocalDate.parse(meta.getString("startedOn"));
        startedOn.set(d);
        return d;
    }

    /** Records the ledger start date once (tomorrow, so the first ledger day is complete). */
    @EventListener(ApplicationReadyEvent.class)
    public void markStart() {
        try {
            mongo.upsert(Query.query(Criteria.where("_id").is(META_ID)),
                    new Update().setOnInsert("startedOn", day(LocalDate.now().plusDays(1))), META);
        } catch (Exception e) {
            log.warn("Usage ledger: could not record its start date: {}", e.getMessage());
        }
    }
}
