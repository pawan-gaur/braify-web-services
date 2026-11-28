package com.braify.feature.support.service;

import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicket.Activity;
import com.braify.feature.support.model.SupportTicket.Status;
import com.braify.feature.support.model.SupportTicketOccurrence;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/** Platform Admin view of support tickets: search, detail, status / assignee / notes. */
@Service
@RequiredArgsConstructor
public class SupportTicketService {

    static final int MAX_NOTE = 5_000;
    static final int MAX_PAGE_SIZE = 100;
    private static final Pattern TICKET_NUMBER = Pattern.compile("^#?(\\d{1,12})$");

    private final MongoTemplate mongo;
    private final SupportTicketAlerts alerts;

    // ── Read ─────────────────────────────────────────────────────────────────

    public Page<SupportTicket> list(List<Status> statuses, String area, String orgId, LocalDate from, LocalDate to,
                                    String q, String assigneeId, String sort, int page, int size) {
        List<Criteria> and = new ArrayList<>();
        if (statuses != null && !statuses.isEmpty()) and.add(Criteria.where("status").in(statuses));
        if (notBlank(area)) and.add(Criteria.where("area").is(area));
        if (notBlank(orgId)) and.add(Criteria.where("orgIds").is(orgId));
        if (notBlank(assigneeId)) {
            and.add("none".equals(assigneeId) ? Criteria.where("assigneeId").is(null) : Criteria.where("assigneeId").is(assigneeId));
        }
        if (from != null) and.add(Criteria.where("lastSeenAt").gte(from.atStartOfDay()));
        if (to != null) and.add(Criteria.where("lastSeenAt").lt(to.plusDays(1).atStartOfDay()));
        if (notBlank(q)) and.add(searchCriteria(q.trim()));

        Query query = and.isEmpty() ? new Query() : Query.query(new Criteria().andOperator(and));
        long total = mongo.count(query, SupportTicket.class);

        Pageable pageable = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE), sortOf(sort));
        query.with(pageable);
        query.fields().exclude("stackTrace", "activity", "affectedActors", "unstoredReferences");
        return new PageImpl<>(mongo.find(query, SupportTicket.class), pageable, total);
    }

    private Criteria searchCriteria(String q) {
        String upper = q.toUpperCase(Locale.ROOT);
        if (ErrorDetails.REFERENCE.matcher(upper).matches()) {
            String ticketId = ticketIdForReference(upper);
            return Criteria.where("_id").is(ticketId != null ? ticketId : "__none__");
        }
        var num = TICKET_NUMBER.matcher(q);
        if (num.matches()) return Criteria.where("number").is(Long.parseLong(num.group(1)));
        String rx = Pattern.quote(q.length() > 200 ? q.substring(0, 200) : q);
        return new Criteria().orOperator(
                Criteria.where("message").regex(rx, "i"),
                Criteria.where("errorType").regex(rx, "i"),
                Criteria.where("feature").regex(rx, "i"),
                Criteria.where("endpoint").regex(rx, "i"),
                Criteria.where("lastActorLabel").regex(rx, "i"));
    }

    private static Sort sortOf(String sort) {
        return switch (sort == null ? "" : sort) {
            case "count" -> Sort.by(Sort.Order.desc("occurrenceCount"), Sort.Order.desc("lastSeenAt"));
            case "created" -> Sort.by(Sort.Order.desc("firstSeenAt"));
            case "affected" -> Sort.by(Sort.Order.desc("affectedCount"), Sort.Order.desc("lastSeenAt"));
            default -> Sort.by(Sort.Order.desc("lastSeenAt"));
        };
    }

    /** Counts per status and the functional areas seen (for the filter). */
    public Map<String, Object> summary() {
        Map<String, Object> counts = new LinkedHashMap<>();
        for (Status s : Status.values()) {
            counts.put(s.name(), mongo.count(Query.query(Criteria.where("status").is(s)), SupportTicket.class));
        }
        List<String> areas = new ArrayList<>(mongo.findDistinct(new Query(), "area", SupportTicket.class, String.class));
        areas.removeIf(a -> a == null || a.isBlank());
        areas.sort(String.CASE_INSENSITIVE_ORDER);
        return Map.of("counts", counts, "areas", areas);
    }

    public SupportTicket get(String id) {
        SupportTicket t = mongo.findById(id, SupportTicket.class);
        if (t == null) throw new RuntimeException("Support ticket not found");
        t.setAffectedActors(null);            // internal keys (ids / emails); the count is enough
        t.setUnstoredReferences(null);
        return t;
    }

    public Page<SupportTicketOccurrence> occurrences(String ticketId, int page, int size) {
        requireExists(ticketId);
        Query q = Query.query(Criteria.where("ticketId").is(ticketId));
        long total = mongo.count(q, SupportTicketOccurrence.class);
        Pageable p = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), MAX_PAGE_SIZE),
                Sort.by(Sort.Order.desc("occurredAt")));
        return new PageImpl<>(mongo.find(q.with(p), SupportTicketOccurrence.class), p, total);
    }

    /** The ticket a reference code (ERR-XXXXXX) belongs to, or null. */
    public String ticketIdForReference(String reference) {
        if (reference == null) return null;
        String ref = reference.trim().toUpperCase(Locale.ROOT);
        if (!ErrorDetails.REFERENCE.matcher(ref).matches()) throw new IllegalArgumentException("Not a valid reference code");
        SupportTicketOccurrence o = mongo.findOne(Query.query(Criteria.where("reference").is(ref)), SupportTicketOccurrence.class);
        if (o != null) return o.getTicketId();
        Query t = Query.query(new Criteria().orOperator(
                Criteria.where("lastReference").is(ref), Criteria.where("unstoredReferences").is(ref)));
        t.fields().include("_id");
        SupportTicket ticket = mongo.findOne(t, SupportTicket.class);
        return ticket != null ? ticket.getId() : null;
    }

    public List<Map<String, String>> assignees() {
        return alerts.platformAdmins().stream()
                .map(a -> Map.of("id", a.getId(), "name", displayName(a), "email", a.getEmail()))
                .toList();
    }

    // ── Write ────────────────────────────────────────────────────────────────

    public SupportTicket updateStatus(String id, Status status, AppUser by) {
        if (status == null) throw new IllegalArgumentException("Status is required");
        SupportTicket current = requireExists(id);
        if (current.getStatus() == status) return get(id);

        LocalDateTime now = LocalDateTime.now();
        Update u = new Update().set("status", status).set("statusChangedAt", now).set("updatedAt", now);
        switch (status) {
            case RESOLVED -> u.set("resolvedAt", now).set("purgeAt", now.plus(SupportTicketRecorder.CLOSED_RETENTION));
            case IGNORED -> u.unset("resolvedAt").set("purgeAt", now.plus(SupportTicketRecorder.CLOSED_RETENTION));
            default -> u.unset("resolvedAt").unset("purgeAt");
        }
        SupportTicketRecorder.pushActivity(u, Activity.builder().id(UUID.randomUUID().toString())
                .type(Activity.Type.STATUS).at(now).byId(by.getId()).byName(displayName(by))
                .from(current.getStatus().name()).to(status.name()).build());
        // Conditional on the status we read, so a concurrent change (e.g. an automatic reopen) isn't overwritten.
        SupportTicket updated = mongo.findAndModify(
                Query.query(Criteria.where("_id").is(id).and("status").is(current.getStatus())),
                u, FindAndModifyOptions.options().returnNew(true), SupportTicket.class);
        if (updated == null) throw new IllegalStateException("The ticket changed while you were editing it. Reload and try again.");
        return get(id);
    }

    public SupportTicket assign(String id, String assigneeId, AppUser by) {
        SupportTicket before = requireExists(id);
        LocalDateTime now = LocalDateTime.now();
        Update u = new Update().set("updatedAt", now);
        String toName;
        if (assigneeId == null || assigneeId.isBlank()) {
            u.unset("assigneeId").unset("assigneeName");
            toName = null;
        } else {
            AppUser target = alerts.platformAdmins().stream().filter(a -> a.getId().equals(assigneeId)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Tickets can only be assigned to an active Platform Admin"));
            toName = displayName(target);
            u.set("assigneeId", target.getId()).set("assigneeName", toName);
        }
        SupportTicketRecorder.pushActivity(u, Activity.builder().id(UUID.randomUUID().toString())
                .type(Activity.Type.ASSIGNED).at(now).byId(by.getId()).byName(displayName(by))
                .from(before.getAssigneeName()).to(toName).build());
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), u, SupportTicket.class);
        return get(id);
    }

    public SupportTicket addNote(String id, String text, AppUser by) {
        String note = text == null ? "" : text.trim();
        if (note.isEmpty()) throw new IllegalArgumentException("Note can't be empty");
        if (note.length() > MAX_NOTE) throw new IllegalArgumentException("Note is too long (max " + MAX_NOTE + " characters)");
        requireExists(id);
        LocalDateTime now = LocalDateTime.now();
        Update u = new Update().set("updatedAt", now);
        SupportTicketRecorder.pushActivity(u, Activity.builder().id(UUID.randomUUID().toString())
                .type(Activity.Type.NOTE).at(now).byId(by.getId()).byName(displayName(by)).text(note).build());
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)), u, SupportTicket.class);
        return get(id);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    private SupportTicket requireExists(String id) {
        Query q = Query.query(Criteria.where("_id").is(id));
        q.fields().include("_id", "status", "assigneeName");
        SupportTicket t = mongo.findOne(q, SupportTicket.class);
        if (t == null) throw new RuntimeException("Support ticket not found");
        return t;
    }

    static String displayName(AppUser u) {
        String n = ((u.getFirstName() != null ? u.getFirstName() : "") + " " + (u.getLastName() != null ? u.getLastName() : "")).trim();
        return n.isEmpty() ? u.getEmail() : n;
    }

    private static boolean notBlank(String s) { return s != null && !s.isBlank(); }
}
