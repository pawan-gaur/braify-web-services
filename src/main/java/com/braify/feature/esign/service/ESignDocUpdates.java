package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignDocument.SignatoryStatus;
import com.braify.feature.esign.model.ESignDocument.Status;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Atomic, targeted writes for e-sign documents.
 *
 * <p>The signing flows used to load the whole document, change one signatory and {@code save()}
 * it back. Two signers submitting at the same moment (or the hourly reminder sweep running
 * alongside a signer) then overwrote each other: a signer's SIGNED status could be lost, the
 * document stuck in PARTIALLY_SIGNED with that signer's link already used, and their signature
 * missing from the certificate. Each method here changes only the fields it owns, and state
 * transitions are conditional so exactly one caller wins.
 */
@Component
@RequiredArgsConstructor
public class ESignDocUpdates {

    /** Statuses in which signers can still act. */
    static final List<Status> SIGNING_OPEN = List.of(Status.PENDING, Status.IN_REVIEW, Status.PARTIALLY_SIGNED);

    private final MongoTemplate mongo;

    private static Query signatory(String docId, String signatoryId) {
        return Query.query(Criteria.where("_id").is(docId).and("signatories.id").is(signatoryId));
    }

    private static Update touched() {
        return new Update().set("updatedAt", LocalDateTime.now());
    }

    /** Signatory opened the link for the first time (PENDING → VIEWED). */
    public void markViewed(String docId, String signatoryId, LocalDateTime now) {
        if (signatoryId == null) return;
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)
                        .and("signatories").elemMatch(Criteria.where("id").is(signatoryId).and("status").is(SignatoryStatus.PENDING))),
                touched().set("signatories.$.status", SignatoryStatus.VIEWED).set("signatories.$.viewedAt", now),
                ESignDocument.class);
    }

    /** First open of the document (PENDING → IN_REVIEW). @return true if this call made the change */
    public boolean markInReview(String docId, LocalDateTime now) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").is(Status.PENDING)),
                touched().set("status", Status.IN_REVIEW).set("viewedAt", now),
                ESignDocument.class).getModifiedCount() > 0;
    }

    /** Records ESIGN/UETA consent once per signatory. */
    public void markConsented(String docId, String signatoryId, LocalDateTime now) {
        if (signatoryId == null) return;
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)
                        .and("signatories").elemMatch(Criteria.where("id").is(signatoryId).and("consentedAt").is(null))),
                touched().set("signatories.$.consentedAt", now),
                ESignDocument.class);
    }

    /**
     * Signatory submitted. Refused (false) when the sender has removed them — a removal and a
     * submit racing each other can't both win.
     */
    public boolean markSigned(String docId, String signatoryId, LocalDateTime now) {
        if (signatoryId == null) return true;   // legacy single-signer document
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)
                        .and("signatories").elemMatch(Criteria.where("id").is(signatoryId).and("status").ne(SignatoryStatus.REMOVED))),
                touched().set("signatories.$.status", SignatoryStatus.SIGNED).set("signatories.$.signedAt", now),
                ESignDocument.class).getModifiedCount() > 0;
    }

    /**
     * Sender removes a signer who hasn't signed, while the document is out for signing. Their
     * current token id is cleared. @return false if they signed / were removed meanwhile, or the
     * document is no longer open
     */
    public boolean removeSignatory(String docId, String signatoryId, String by, String reason, LocalDateTime now) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").in(SIGNING_OPEN)
                        .and("signatories").elemMatch(Criteria.where("id").is(signatoryId)
                                .and("status").in(SignatoryStatus.PENDING, SignatoryStatus.VIEWED, null))),
                touched().set("signatories.$.status", SignatoryStatus.REMOVED)
                        .set("signatories.$.removedAt", now).set("signatories.$.removedBy", by)
                        .set("signatories.$.removedReason", reason).set("signatories.$.tokenJti", null),
                ESignDocument.class).getModifiedCount() > 0;
    }

    /** Undo a removal (only while the document is still out for signing). */
    public boolean restoreSignatory(String docId, String signatoryId) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").in(SIGNING_OPEN)
                        .and("signatories").elemMatch(Criteria.where("id").is(signatoryId).and("status").is(SignatoryStatus.REMOVED))),
                touched().set("signatories.$.status", SignatoryStatus.PENDING)
                        .unset("signatories.$.removedAt").unset("signatories.$.removedBy").unset("signatories.$.removedReason")
                        .unset("signatories.$.viewedAt").unset("signatories.$.consentedAt"),
                ESignDocument.class).getModifiedCount() > 0;
    }

    /**
     * Moves the document to SIGNED only if it is still open and every signatory has signed.
     * Exactly one concurrent caller gets a non-null result — that caller finalizes.
     * @return the updated document, or null if not everyone has signed yet / someone else won
     */
    public ESignDocument completeIfAllSigned(String docId, LocalDateTime now) {
        // Every signatory is SIGNED or REMOVED (nobody still to sign) and at least one actually signed.
        // Legacy documents have no signatories array at all.
        Query q = Query.query(new Criteria().andOperator(
                Criteria.where("_id").is(docId).and("status").in(SIGNING_OPEN),
                Criteria.where("signatories").not().elemMatch(
                        Criteria.where("status").nin(SignatoryStatus.SIGNED, SignatoryStatus.REMOVED)),
                new Criteria().orOperator(
                        Criteria.where("signatories").exists(false),
                        Criteria.where("signatories").size(0),
                        Criteria.where("signatories").elemMatch(Criteria.where("status").is(SignatoryStatus.SIGNED)))));
        return mongo.findAndModify(q, touched().set("status", Status.SIGNED).set("submittedAt", now),
                FindAndModifyOptions.options().returnNew(true), ESignDocument.class);
    }

    /** At least one (but not every) signatory has signed. Never moves a document backwards. */
    public void markPartiallySigned(String docId) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").in(Status.PENDING, Status.IN_REVIEW)),
                touched().set("status", Status.PARTIALLY_SIGNED), ESignDocument.class);
    }

    /** A new signing token was issued to the signatory (invite / reminder / resend). */
    public void setSignatoryToken(String docId, ESignDocument.Signatory s) {
        Update u = touched().set("signatories.$.tokenJti", s.getTokenJti());
        if (s.getInvitedAt() != null) u.set("signatories.$.invitedAt", s.getInvitedAt());
        mongo.updateFirst(signatory(docId, s.getId()), u, ESignDocument.class);
    }

    /** Reminder sent to the signatory (its token was re-issued as part of it). */
    public void recordReminder(String docId, ESignDocument.Signatory s) {
        Update u = touched()
                .set("signatories.$.lastReminderAt", s.getLastReminderAt())
                .inc("signatories.$.reminderCount", 1);
        if (s.getTokenJti() != null) u.set("signatories.$.tokenJti", s.getTokenJti());
        if (s.getInvitedAt() != null) u.set("signatories.$.invitedAt", s.getInvitedAt());
        mongo.updateFirst(signatory(docId, s.getId()), u, ESignDocument.class);
    }

    public void setRemindersOptedOut(String docId, String signatoryId, boolean optOut) {
        mongo.updateFirst(signatory(docId, signatoryId),
                touched().set("signatories.$.remindersOptedOut", optOut), ESignDocument.class);
    }

    /** Appends a signer attachment without rewriting the rest of the document. */
    public void addAttachment(String docId, ESignDocument.ClientAttachment a) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)),
                touched().push("clientAttachments", a), ESignDocument.class);
    }

    /**
     * Finalization result: only applies while the document is still SIGNED (never overwrites a
     * COMPLETED or CANCELLED document). @return true if applied
     */
    public boolean markCompleted(String docId, String signedFileId, String hash, LocalDateTime now) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").is(Status.SIGNED)),
                touched().set("status", Status.COMPLETED).set("signedFileId", signedFileId)
                        .set("signedPdfHash", hash).set("completedAt", now).set("finalizeError", null),
                ESignDocument.class).getModifiedCount() > 0;
    }

    public void setCompletionNotifications(String docId, List<ESignDocument.CompletionNotification> n) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)),
                touched().set("completionNotifications", n), ESignDocument.class);
    }

    /** Finalization failed: count the attempt and keep the error (only while still SIGNED). */
    public void recordFinalizeFailure(String docId, String error) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId).and("status").is(Status.SIGNED)),
                touched().inc("finalizeAttempts", 1).set("finalizeError", error), ESignDocument.class);
    }

    public void resetFinalizeAttempts(String docId) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)),
                touched().set("finalizeAttempts", 0), ESignDocument.class);
    }

    /** Generic targeted $set for document-level fields. */
    public void set(String docId, Map<String, Object> fields) {
        Update u = touched();
        fields.forEach(u::set);
        mongo.updateFirst(Query.query(Criteria.where("_id").is(docId)), u, ESignDocument.class);
    }
}
