package com.braify.feature.emaillog.service;

import com.braify.feature.emaillog.model.EmailLog;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The one place that answers "how many emails were sent". Every outbound email writes an
 * {@code email_logs} row per delivered address — the To recipient and one row per CC — for bulk
 * campaigns, every e-sign email (each signatory's invitation / reminder / completion copy, CC
 * notices), single template sends, API sends, invites, password resets, sign-in codes, onboarding,
 * config test emails and support alerts. So a count of SENT rows is the true number of emails.
 *
 * <p>Logging started on 2026-08-09. For all-time totals, bulk campaigns created before the first log
 * row are added from their recipient counters so older history isn't lost (those campaigns' CC copies
 * were never recorded and can't be recovered).
 */
@Component
@RequiredArgsConstructor
public class EmailCounts {

    private static final String LOGS = "email_logs";
    private static final String JOBS = "bulk_email_jobs";

    private final MongoTemplate mongo;

    private static Criteria sent(String orgId, LocalDateTime from) {
        Criteria c = Criteria.where("status").is(EmailLog.Status.SENT.name());
        if (orgId != null) c = c.and("orgId").is(orgId);
        if (from != null) c = c.and("createdAt").gte(from);
        return c;
    }

    /** Emails sent by one org since {@code from} (null = all logged time). */
    public long sentSince(String orgId, LocalDateTime from) {
        return mongo.count(new Query(sent(orgId, from)), LOGS);
    }

    /** Emails sent since {@code from}, grouped by org id (rows without an org are left out). */
    public Map<String, Long> sentByOrgSince(LocalDateTime from) {
        Criteria c = sent(null, from).and("orgId").ne(null);
        return group(Aggregation.newAggregation(Aggregation.match(c),
                Aggregation.group("orgId").count().as("n")), LOGS);
    }

    /** All emails ever sent: by one org, or across the platform when {@code orgId} is null. */
    public long allTime(String orgId) {
        long logged = sentSince(orgId, null);
        LocalDateTime cutover = firstLogAt();
        List<Criteria> legacy = new ArrayList<>();
        if (cutover != null) legacy.add(Criteria.where("createdAt").lt(cutover));
        if (orgId != null) legacy.add(Criteria.where("orgId").is(orgId));
        Criteria match = legacy.isEmpty() ? new Criteria() : new Criteria().andOperator(legacy);
        Map<String, Long> m = group(Aggregation.newAggregation(Aggregation.match(match),
                Aggregation.group().sum("sentCount").as("n")), JOBS);
        return logged + m.values().stream().mapToLong(Long::longValue).sum();
    }

    /** {@link #allTime} for every org in two aggregations. */
    public Map<String, Long> allTimeByOrg() {
        Map<String, Long> out = new HashMap<>(sentByOrgSince(null));
        LocalDateTime cutover = firstLogAt();
        Criteria match = cutover != null ? Criteria.where("createdAt").lt(cutover) : new Criteria();
        group(Aggregation.newAggregation(Aggregation.match(match),
                Aggregation.group("orgId").sum("sentCount").as("n")), JOBS)
                .forEach((org, n) -> out.merge(org, n, Long::sum));
        return out;
    }

    /** CC copies delivered for one bulk campaign. */
    public long ccSentForBulkJob(String jobId) {
        return mongo.count(new Query(Criteria.where("relatedId").is(jobId)
                .and("relatedType").is(EmailLog.RelatedType.BULK_EMAIL_JOB.name())
                .and("cc").is(true)
                .and("status").is(EmailLog.Status.SENT.name())), LOGS);
    }

    /** When email logging began (oldest log row), or null if nothing was ever logged. */
    public LocalDateTime firstLogAt() {
        Query q = new Query().with(Sort.by(Sort.Direction.ASC, "createdAt")).limit(1);
        q.fields().include("createdAt");
        EmailLog first = mongo.findOne(q, EmailLog.class, LOGS);
        return first != null ? first.getCreatedAt() : null;
    }

    private Map<String, Long> group(Aggregation agg, String collection) {
        Map<String, Long> map = new HashMap<>();
        for (Document d : mongo.aggregate(agg, collection, Document.class).getMappedResults()) {
            Object id = d.get("_id");
            Object n = d.get("n");
            map.merge(id != null ? id.toString() : "", n instanceof Number num ? num.longValue() : 0L, Long::sum);
        }
        return map;
    }
}
