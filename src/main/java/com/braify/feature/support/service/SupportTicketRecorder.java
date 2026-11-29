package com.braify.feature.support.service;

import com.braify.feature.esign.service.ESignTokenService;
import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicket.Activity;
import com.braify.feature.support.model.SupportTicket.Status;
import com.braify.feature.support.model.SupportTicketOccurrence;
import com.braify.feature.support.model.SupportTicketOccurrence.ActorType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Turns an {@link ErrorEvent} into ticket / occurrence writes. One ticket per fingerprint:
 * a new fingerprint opens a ticket, a repeat counts on the existing one, and a repeat of a
 * RESOLVED ticket reopens it. Only "new" and "reopened" trigger alerts. IGNORED tickets keep
 * counting silently.
 *
 * <p>All writes are conditional / atomic, so several nodes (or threads) recording the same error at
 * once still produce exactly one ticket, one reopen and one alert.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SupportTicketRecorder {

    static final Duration CLOSED_RETENTION = Duration.ofDays(180);
    static final Duration OCCURRENCE_RETENTION = Duration.ofDays(90);
    static final int MAX_AFFECTED_ACTORS = 500;
    static final int MAX_ORGS = 200;
    static final int MAX_UNSTORED_REFERENCES = 200;
    /** Occurrence rows stored per ticket per hour (per node); the rest are only counted. */
    static final int STORED_OCCURRENCES_PER_HOUR = 60;
    static final int MAX_ACTIVITY = 500;

    private static final String COUNTER_COLLECTION = "support_ticket_counters";
    static final String INFRA_AREA = "Infrastructure";
    static final String INFRA_ACTION = "Database unreachable";

    private final MongoTemplate mongo;
    private final ObjectProvider<ESignTokenService> tokenService;
    private final SupportTicketAlerts alerts;

    private final Map<String, long[]> sampling = new ConcurrentHashMap<>();   // fingerprint → [hour, count]

    /** Who an event is about, after looking up names. */
    record Actor(String key, String label, String userEmail, String userName, String orgId, String orgName,
                 String apiKeyName, String documentId, String documentTitle) {}

    public void record(ErrorEvent e) {
        Actor actor = resolveActor(e);
        Throwable root = ErrorDetails.rootCause(e.error());
        String errorType = root.getClass().getName();
        String frame = ErrorDetails.appFrame(e.error());
        // A database outage hits every job and endpoint at once: one ticket, not dozens. Each
        // occurrence still records where it happened.
        boolean infra = ErrorDetails.isDatabaseUnavailable(e.error());
        String place = e.kind() == SupportTicket.Kind.JOB ? e.jobName() : e.endpoint();
        String fingerprint = infra
                ? ErrorDetails.fingerprint("INFRA", null, "database", "database-unreachable", null)
                : ErrorDetails.fingerprint(e.kind().name(), e.httpMethod(), place, errorType, frame);
        String area = infra ? INFRA_AREA : e.area();
        String action = infra ? INFRA_ACTION : e.action();
        String feature = infra ? INFRA_AREA + " › " + INFRA_ACTION : e.feature();
        // A ResponseStatusException's own text is just "500 INTERNAL_SERVER_ERROR ..."; show the cause's.
        Throwable described = e.error() instanceof org.springframework.web.server.ResponseStatusException && root != e.error()
                ? root : e.error();
        String message = ErrorDetails.message(described);
        String stack = ErrorDetails.stackTrace(e.error());
        LocalDateTime now = e.occurredAt();

        java.util.function.Supplier<Update> common = () -> new Update()
                .inc("occurrenceCount", 1)
                .set("lastSeenAt", now).set("lastReference", e.reference()).set("lastActorLabel", actor.label())
                .set("message", message).set("stackTrace", stack).set("httpStatus", e.httpStatus())
                .set("feature", feature).set("area", area).set("action", action)
                .set("updatedAt", now);

        SupportTicket ticket = null;
        boolean created = false, reopened = false;
        for (int attempt = 0; attempt < 3 && ticket == null; attempt++) {
            // 1. A resolved error came back → reopen (exactly one caller wins).
            Update reopen = common.get()
                    .set("status", Status.OPEN).set("statusChangedAt", now)
                    .unset("purgeAt").unset("resolvedAt")
                    .inc("reopenCount", 1);
            pushActivity(reopen, Activity.builder().id(UUID.randomUUID().toString()).type(Activity.Type.REOPENED)
                    .at(now).from(Status.RESOLVED.name()).to(Status.OPEN.name())
                    .text("The error happened again (reference " + e.reference() + ")").build());
            ticket = mongo.findAndModify(
                    Query.query(Criteria.where("fingerprint").is(fingerprint).and("status").is(Status.RESOLVED)),
                    reopen, FindAndModifyOptions.options().returnNew(true), SupportTicket.class);
            if (ticket != null) { reopened = true; break; }

            // 2. Existing open / in-progress / ignored ticket → just count.
            ticket = mongo.findAndModify(
                    Query.query(Criteria.where("fingerprint").is(fingerprint).and("status").ne(Status.RESOLVED)),
                    common.get(), FindAndModifyOptions.options().returnNew(true), SupportTicket.class);
            if (ticket != null) {
                if (ticket.getStatus() == Status.IGNORED) {
                    // Ignored errors are deleted 180 days after they stop happening.
                    mongo.updateFirst(Query.query(Criteria.where("_id").is(ticket.getId()).and("status").is(Status.IGNORED)),
                            new Update().set("purgeAt", now.plus(CLOSED_RETENTION)), SupportTicket.class);
                }
                break;
            }

            // 3. First time → new ticket. A concurrent insert of the same fingerprint loses on the
            //    unique index and loops back to count on the winner's ticket.
            try {
                ticket = mongo.insert(SupportTicket.builder()
                        .number(nextNumber())
                        .fingerprint(fingerprint)
                        .status(Status.OPEN)
                        .kind(e.kind())
                        .feature(feature).area(area).action(action)
                        .httpMethod(infra ? null : e.httpMethod()).endpoint(infra ? null : e.endpoint())
                        .jobName(infra ? null : e.jobName()).httpStatus(e.httpStatus())
                        .errorType(errorType).message(message).stackTrace(stack).topFrame(frame)
                        .occurrenceCount(1).firstSeenAt(now).lastSeenAt(now)
                        .lastReference(e.reference()).lastActorLabel(actor.label())
                        .activity(new ArrayList<>(List.of(Activity.builder().id(UUID.randomUUID().toString())
                                .type(Activity.Type.CREATED).at(now).to(Status.OPEN.name())
                                .text("Raised automatically (reference " + e.reference() + ")").build())))
                        .statusChangedAt(now).createdAt(now).updatedAt(now)
                        .build());
                created = true;
            } catch (DuplicateKeyException race) {
                ticket = null;
            }
        }
        if (ticket == null) {
            log.warn("Support ticket for {} could not be recorded after retries", e.reference());
            return;
        }

        storeOccurrence(ticket, e, actor, errorType, message);
        trackAffected(ticket.getId(), actor);

        if (created || reopened) {
            try {
                alerts.ticketRaised(ticket, reopened);
            } catch (Exception ex) {
                log.warn("Support ticket #{} alert failed: {}", ticket.getNumber(), ex.getMessage());
            }
        }
    }

    // ── Occurrences ──────────────────────────────────────────────────────────

    private void storeOccurrence(SupportTicket t, ErrorEvent e, Actor a, String errorType, String message) {
        if (!sample(t.getFingerprint(), e.occurredAt())) {
            // Error storm: keep the count accurate and the reference findable, skip the row.
            mongo.updateFirst(Query.query(Criteria.where("_id").is(t.getId())),
                    new Update().push("unstoredReferences").slice(-MAX_UNSTORED_REFERENCES).each(e.reference()),
                    SupportTicket.class);
            return;
        }
        try {
            mongo.insert(SupportTicketOccurrence.builder()
                    .ticketId(t.getId())
                    .reference(e.reference())
                    .occurredAt(e.occurredAt())
                    .actorType(e.actorType())
                    .userId(e.userId()).userEmail(a.userEmail()).userName(a.userName()).role(e.role())
                    .orgId(a.orgId()).orgName(a.orgName())
                    .apiKeyId(e.apiKeyId()).apiKeyName(a.apiKeyName())
                    .documentId(a.documentId()).documentTitle(a.documentTitle())
                    .jobName(e.jobName())
                    .httpMethod(e.httpMethod()).endpoint(e.endpoint()).httpStatus(e.httpStatus())
                    .errorType(errorType).message(message)
                    .expiresAt(e.occurredAt().plus(OCCURRENCE_RETENTION))
                    .build());
        } catch (DuplicateKeyException dup) {
            log.debug("Duplicate support reference {} — occurrence skipped", e.reference());
        }
    }

    /** At most {@link #STORED_OCCURRENCES_PER_HOUR} stored rows per fingerprint per clock hour. */
    boolean sample(String fingerprint, LocalDateTime now) {
        long hour = now.truncatedTo(ChronoUnit.HOURS).toEpochSecond(java.time.ZoneOffset.UTC);
        if (sampling.size() > 5_000) sampling.clear();
        long[] w = sampling.compute(fingerprint, (k, v) -> {
            if (v == null || v[0] != hour) return new long[]{hour, 1};
            v[1]++;
            return v;
        });
        return w[1] <= STORED_OCCURRENCES_PER_HOUR;
    }

    private void trackAffected(String ticketId, Actor a) {
        if (a.key() != null) {
            // Only a real addition bumps the count; once the set is full the count stops at the cap.
            mongo.updateFirst(Query.query(Criteria.where("_id").is(ticketId)
                            .and("affectedActors").ne(a.key())
                            .and("affectedActors." + (MAX_AFFECTED_ACTORS - 1)).exists(false)),
                    new Update().addToSet("affectedActors", a.key()).inc("affectedCount", 1), SupportTicket.class);
        }
        if (a.orgId() != null) {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(ticketId)
                            .and("orgIds." + (MAX_ORGS - 1)).exists(false)),
                    new Update().addToSet("orgIds", a.orgId()), SupportTicket.class);
        }
    }

    // ── Who ──────────────────────────────────────────────────────────────────

    Actor resolveActor(ErrorEvent e) {
        String orgId = e.orgId();
        String email = e.userEmail(), name = e.userName(), apiKeyName = null, docId = null, docTitle = null;

        if (e.signingToken() != null) {
            var peek = tokenService.getObject().peekSigningToken(e.signingToken());
            if (peek.isPresent()) { docId = peek.get().documentId(); email = peek.get().email(); }
        } else if (e.viewToken() != null) {
            var view = tokenService.getObject().validateViewToken(e.viewToken());
            if (view.isPresent()) docId = view.get().documentId();
        }
        if (docId != null) {
            Document d = findFields("esign_documents", docId, "title", "orgId");
            if (d != null) {
                docTitle = d.getString("title");
                if (orgId == null) orgId = d.getString("orgId");
            }
        }
        if (e.apiKeyId() != null) {
            Document k = findFields("org_api_keys", e.apiKeyId(), "name");
            apiKeyName = k != null ? k.getString("name") : null;
        }
        String orgName = null;
        if (orgId != null) {
            Document o = findFields("organizations", orgId, "name");
            orgName = o != null ? o.getString("name") : null;
        }
        String org = orgName != null ? orgName : orgId;

        String key, label;
        switch (e.actorType()) {
            case USER -> {
                key = "user:" + e.userId();
                label = join(name != null && !name.isBlank() ? name + " <" + email + ">" : email,
                        e.role() != null ? roleLabel(e.role()) : null, org);
            }
            case SIGNER -> {
                key = "signer:" + (email != null ? email.toLowerCase(Locale.ROOT) : "unknown");
                label = join("Signer " + (email != null ? email : "(link not identified)"),
                        docTitle != null ? "Document \"" + docTitle + "\"" : null, org);
            }
            case API_KEY -> {
                key = "apikey:" + e.apiKeyId();
                label = join("API key \"" + (apiKeyName != null ? apiKeyName : "?") + "\""
                        + (e.apiKeyPrefix() != null ? " (" + e.apiKeyPrefix() + "…)" : ""), org);
            }
            case SYSTEM -> {
                key = "system";
                label = join("System", e.jobName(), org);
            }
            default -> {
                key = null;
                label = "Anonymous (not signed in)";
            }
        }
        return new Actor(key, label, email, name, orgId, orgName, apiKeyName, docId, docTitle);
    }

    private Document findFields(String collection, String id, String... fields) {
        try {
            Query q = idQuery(id);
            for (String f : fields) q.fields().include(f);
            return mongo.findOne(q, Document.class, collection);
        } catch (Exception ex) {
            return null;
        }
    }

    /** _id may be stored as ObjectId or string depending on how the document was created. */
    private static Query idQuery(String id) {
        if (org.bson.types.ObjectId.isValid(id)) {
            return Query.query(new Criteria().orOperator(
                    Criteria.where("_id").is(new org.bson.types.ObjectId(id)), Criteria.where("_id").is(id)));
        }
        return Query.query(Criteria.where("_id").is(id));
    }

    static String roleLabel(String role) {
        return switch (role) {
            case "PLATFORM_ADMIN" -> "Platform Admin";
            case "ORG_ADMIN" -> "Org Admin";
            case "ADMIN" -> "Admin";
            case "USER" -> "User";
            default -> role;
        };
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            if (!sb.isEmpty()) sb.append(" · ");
            sb.append(p);
        }
        return ErrorDetails.truncate(sb.toString(), 300);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private long nextNumber() {
        Document c = mongo.findAndModify(Query.query(Criteria.where("_id").is("ticket")),
                new Update().inc("seq", 1L), FindAndModifyOptions.options().upsert(true).returnNew(true),
                Document.class, COUNTER_COLLECTION);
        Object seq = c != null ? c.get("seq") : null;
        return seq instanceof Number n ? 1000 + n.longValue() : System.currentTimeMillis();
    }

    static void pushActivity(Update u, Activity a) {
        u.push("activity").slice(-MAX_ACTIVITY).each(a);
    }
}
