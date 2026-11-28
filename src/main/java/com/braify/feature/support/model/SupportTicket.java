package com.braify.feature.support.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * One distinct unexpected server error (5xx or background-job failure), raised automatically and
 * visible to Platform Admins only. Repeats of the same error (same {@link #fingerprint}) add to
 * this ticket instead of creating new ones; each repeat is kept as a
 * {@link SupportTicketOccurrence} for 90 days.
 *
 * <p>Retention: OPEN / IN_PROGRESS tickets are kept until closed. RESOLVED / IGNORED tickets get
 * {@link #purgeAt} (180 days after closing, or after the last occurrence of an ignored error) and
 * Mongo's TTL monitor deletes them then.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "support_tickets")
@CompoundIndex(name = "idx_status_lastSeen", def = "{'status': 1, 'lastSeenAt': -1}")
public class SupportTicket {

    public enum Status { OPEN, IN_PROGRESS, RESOLVED, IGNORED }

    /** Where the error happened: an HTTP request or a background job. */
    public enum Kind { REQUEST, JOB }

    @Id
    private String id;

    /** Human-friendly sequential number (#1042). */
    @Indexed(unique = true)
    private long number;

    /** Hash of kind + endpoint/job + root exception type + first app stack frame. */
    @Indexed(unique = true)
    private String fingerprint;

    private Status status;
    private Kind kind;

    /** Readable functionality, e.g. "E-Sign — Creator › Send document" (= area + " › " + action). */
    private String feature;
    @Indexed
    private String area;
    private String action;

    private String httpMethod;
    /** Route pattern with variables, e.g. /api/esign/documents/{id}/send — never the raw URL. */
    private String endpoint;
    private String jobName;
    private Integer httpStatus;

    /** Root-cause exception class (fully qualified). */
    private String errorType;
    /** Latest message (redacted, truncated). */
    private String message;
    /** Latest stack trace (redacted, truncated). */
    private String stackTrace;
    /** First application frame of the root cause, e.g. com.braify...ESignDocumentService#send. */
    private String topFrame;

    private long occurrenceCount;
    private LocalDateTime firstSeenAt;
    @Indexed
    private LocalDateTime lastSeenAt;
    /** Reference code of the latest occurrence (what the user was shown). */
    private String lastReference;
    /** "Jane Doe <jane@acme.com> · Acme" — who hit it most recently. */
    private String lastActorLabel;

    /** Distinct affected actors ("user:&lt;id&gt;", "signer:&lt;email&gt;", "apikey:&lt;id&gt;", "system"); capped. */
    @Builder.Default
    private Set<String> affectedActors = new LinkedHashSet<>();
    /** Size of {@link #affectedActors} (kept alongside so lists don't load the set). */
    private long affectedCount;
    /** Organisations the error happened in; capped. */
    @Indexed
    @Builder.Default
    private Set<String> orgIds = new LinkedHashSet<>();

    /** References of occurrences not stored individually (error storm sampling); newest last, capped. */
    @Builder.Default
    private List<String> unstoredReferences = new ArrayList<>();

    private String assigneeId;
    private String assigneeName;

    @Builder.Default
    private List<Activity> activity = new ArrayList<>();

    private int reopenCount;
    private LocalDateTime resolvedAt;
    private LocalDateTime statusChangedAt;

    /** TTL — set only while RESOLVED / IGNORED. */
    @Indexed(expireAfterSeconds = 0)
    private LocalDateTime purgeAt;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** History entry: creation, reopen, status / assignee change or an internal note. */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Activity {
        public enum Type { CREATED, REOPENED, STATUS, ASSIGNED, NOTE }
        private String id;
        private Type type;
        private LocalDateTime at;
        /** null = system */
        private String byId;
        private String byName;
        private String from;
        private String to;
        private String text;
    }
}
