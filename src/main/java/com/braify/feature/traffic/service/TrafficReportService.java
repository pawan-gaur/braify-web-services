package com.braify.feature.traffic.service;

import com.braify.feature.organization.model.Organization;
import com.braify.feature.traffic.model.AccessEvent;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** Aggregations over {@code access_events} for the Platform Admin "Traffic &amp; locations" page. */
@Service
@RequiredArgsConstructor
public class TrafficReportService {

    public static final int MAX_DAYS = 366;

    private final MongoTemplate mongo;

    /** Report filters; {@code from}/{@code to} are UTC dates (inclusive). */
    public record Filter(LocalDate from, LocalDate to, AccessEvent.Type type, String orgId, String countryCode,
                         String region, String q) {
        public Filter {
            if (to == null) to = LocalDate.now();
            if (from == null) from = to.minusDays(29);
            if (from.isAfter(to)) throw new IllegalArgumentException("'from' must be on or before 'to'");
            if (ChronoUnit.DAYS.between(from, to) > MAX_DAYS) throw new IllegalArgumentException("Choose a range of at most a year");
        }
    }

    Criteria criteria(Filter f) {
        Criteria c = Criteria.where("at").gte(f.from().atStartOfDay()).lt(f.to().plusDays(1).atStartOfDay());
        // Plain values only: the summary passes this query to the raw driver, which has no codec for enums.
        if (f.type() != null) c = c.and("type").is(f.type().name());
        if (notBlank(f.orgId())) c = c.and("orgId").is(f.orgId());
        if (notBlank(f.countryCode())) c = c.and("countryCode").is(f.countryCode().toUpperCase());
        if (notBlank(f.region())) c = c.and("region").is(f.region());
        if (notBlank(f.q())) {
            Pattern p = Pattern.compile(Pattern.quote(f.q().trim()), Pattern.CASE_INSENSITIVE);
            c = c.orOperator(Criteria.where("ip").regex(p), Criteria.where("email").regex(p),
                    Criteria.where("city").regex(p), Criteria.where("path").regex(p), Criteria.where("apiKeyPrefix").regex(p));
        }
        return c;
    }

    private Document match(Filter f) {
        return new Document("$match", Query.query(criteria(f)).getQueryObject());
    }

    /** Totals, per-day series and the top lists for the page. */
    public Map<String, Object> summary(Filter f) {
        Document match = match(f);
        Map<String, Object> out = new LinkedHashMap<>();

        Document totals = first(List.of(match, new Document("$group", new Document("_id", null)
                .append("events", new Document("$sum", 1))
                .append("ips", new Document("$addToSet", "$ip"))
                .append("visitors", new Document("$addToSet", "$visitorId"))
                .append("users", new Document("$addToSet", "$userId"))
                .append("countries", new Document("$addToSet", "$countryCode"))
                .append("orgs", new Document("$addToSet", "$orgId"))),
                new Document("$project", new Document("events", 1)
                        .append("uniqueIps", size("$ips")).append("uniqueVisitors", size("$visitors"))
                        .append("uniqueUsers", size("$users")).append("countries", size("$countries"))
                        .append("orgs", size("$orgs")))));
        Map<String, Object> t = new LinkedHashMap<>();
        for (String k : List.of("events", "uniqueIps", "uniqueVisitors", "uniqueUsers", "countries", "orgs")) {
            t.put(k, totals != null && totals.get(k) != null ? ((Number) totals.get(k)).longValue() : 0L);
        }
        out.put("totals", t);
        out.put("byType", group(match, "$type", 10));
        out.put("byDay", aggregate(List.of(match,
                new Document("$group", new Document("_id", new Document("$dateToString", new Document("format", "%Y-%m-%d").append("date", "$at")))
                        .append("count", new Document("$sum", 1)).append("ips", new Document("$addToSet", "$ip"))),
                new Document("$project", new Document("count", 1).append("uniqueIps", size("$ips"))),
                new Document("$sort", new Document("_id", 1)))));
        out.put("byCountry", aggregate(List.of(match,
                new Document("$group", new Document("_id", new Document("code", "$countryCode").append("name", "$country"))
                        .append("count", new Document("$sum", 1)).append("ips", new Document("$addToSet", "$ip"))),
                new Document("$project", new Document("count", 1).append("uniqueIps", size("$ips"))),
                new Document("$sort", new Document("count", -1)), new Document("$limit", 100))));
        out.put("byRegion", aggregate(List.of(match,
                new Document("$group", new Document("_id", new Document("code", "$countryCode").append("region", "$region"))
                        .append("count", new Document("$sum", 1))),
                new Document("$sort", new Document("count", -1)), new Document("$limit", 25))));
        out.put("byCity", aggregate(List.of(match,
                new Document("$group", new Document("_id", new Document("code", "$countryCode").append("region", "$region").append("city", "$city"))
                        .append("count", new Document("$sum", 1))
                        .append("lat", new Document("$first", "$latitude")).append("lon", new Document("$first", "$longitude"))),
                new Document("$sort", new Document("count", -1)), new Document("$limit", 25))));
        out.put("byDevice", group(match, "$deviceType", 10));
        out.put("byBrowser", group(match, "$browser", 10));
        out.put("byOs", group(match, "$os", 10));
        out.put("topPages", group(match, "$path", 15));
        out.put("topReferrers", group(match, "$referrer", 15));
        out.put("topCampaigns", group(match, "$utmSource", 15));
        out.put("topIps", aggregate(List.of(match,
                new Document("$group", new Document("_id", "$ip").append("count", new Document("$sum", 1))
                        .append("country", new Document("$first", "$country")).append("city", new Document("$first", "$city"))
                        .append("last", new Document("$max", "$at"))),
                new Document("$sort", new Document("count", -1)), new Document("$limit", 15))));
        List<Map<String, Object>> orgs = group(match, "$orgId", 15);
        Map<String, String> names = orgNames(orgs.stream().map(m -> (String) m.get("key")).toList());
        orgs.forEach(m -> m.put("name", names.getOrDefault((String) m.get("key"), null)));
        out.put("topOrgs", orgs);
        return out;
    }

    /** Newest-first page of events. */
    public Map<String, Object> events(Filter f, int page, int size) {
        int sz = Math.min(Math.max(size, 1), 200);
        Query q = Query.query(criteria(f)).with(Sort.by(Sort.Direction.DESC, "at")).skip((long) Math.max(page, 0) * sz).limit(sz);
        List<AccessEvent> items = mongo.find(q, AccessEvent.class);
        long total = mongo.count(Query.query(criteria(f)), AccessEvent.class);
        Map<String, String> names = orgNames(items.stream().map(AccessEvent::getOrgId).toList());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (AccessEvent e : items) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("event", e);
            m.put("orgName", e.getOrgId() != null ? names.get(e.getOrgId()) : null);
            rows.add(m);
        }
        return Map.of("items", rows, "total", total, "page", Math.max(page, 0), "size", sz);
    }

    /** Events for CSV export (newest first, capped). */
    public List<AccessEvent> export(Filter f, int max) {
        return mongo.find(Query.query(criteria(f)).with(Sort.by(Sort.Direction.DESC, "at")).limit(max), AccessEvent.class);
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private List<Map<String, Object>> group(Document match, String field, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Document d : mongo.getCollection("access_events").aggregate(List.of(match,
                new Document("$group", new Document("_id", field).append("count", new Document("$sum", 1))),
                new Document("$sort", new Document("count", -1)), new Document("$limit", limit)))) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", d.get("_id"));
            m.put("count", ((Number) d.get("count")).longValue());
            out.add(m);
        }
        return out;
    }

    private List<Map<String, Object>> aggregate(List<Document> pipeline) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Document d : mongo.getCollection("access_events").aggregate(pipeline)) {
            Map<String, Object> m = new LinkedHashMap<>();
            Object id = d.get("_id");
            if (id instanceof Document idDoc) m.putAll(idDoc); else m.put("key", id);
            d.forEach((k, v) -> {
                if ("_id".equals(k)) return;
                if (v instanceof java.util.Date date) v = java.time.LocalDateTime.ofInstant(date.toInstant(), java.time.ZoneOffset.UTC);   // serialised like other UTC times (trailing Z)
                else if (v instanceof Number n && !(v instanceof Double)) v = n.longValue();
                m.put(k, v);
            });
            out.add(m);
        }
        return out;
    }

    private Document first(List<Document> pipeline) {
        return mongo.getCollection("access_events").aggregate(pipeline).first();
    }

    static Document size(String arrayField) {
        // nulls ($addToSet keeps a null when the field is missing) don't count as a unique value
        return new Document("$size", new Document("$filter", new Document("input", arrayField).append("cond",
                new Document("$ne", java.util.Arrays.asList("$$this", null)))));   // List.of rejects null
    }

    private Map<String, String> orgNames(List<String> ids) {
        List<String> clean = ids.stream().filter(TrafficReportService::notBlank).distinct().toList();
        Map<String, String> out = new HashMap<>();
        if (clean.isEmpty()) return out;
        for (Organization o : mongo.find(Query.query(Criteria.where("_id").in(clean)), Organization.class)) out.put(o.getId(), o.getName());
        return out;
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }
}
