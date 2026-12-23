package com.braify.feature.esign.service;

import com.braify.feature.esign.dto.DocumentResponse;
import com.braify.feature.esign.dto.SignFieldRequest;
import com.braify.feature.esign.exception.SigningLinkException;
import com.braify.feature.esign.model.ESignAuditEvent;
import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignSignatureField;
import com.braify.feature.esign.model.ESignSigningToken;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.feature.esign.repository.ESignDocumentRepository;
import com.braify.feature.esign.repository.ESignSignatureFieldRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class ESignClientService {

    private final ESignDocumentRepository      docRepo;
    private final ESignEvents                  esignEvents;
    private final ESignSignatureFieldRepository fieldRepo;
    private final AppUserRepository            userRepo;
    private final ESignTokenService            tokenService;
    private final com.braify.feature.support.service.ErrorReporter errorReporter;
    private final ESignPdfService              pdfService;
    private final ESignEmailService            emailService;
    private final ESignAuditService            auditService;
    private final ESignStorageService          esignStorage;
    private final ESignDocUpdates              docUpdates;
    private final com.braify.security.OrgFeatureAccessService orgAccess;
    private final com.braify.feature.notification.service.NotificationService notificationService;

    // ── Open document (validate token, return doc + fields) ─────────────────

    public DocumentResponse openDocument(String rawJwt, String ip, String ua) {
        ESignSigningToken token = validateToken(rawJwt);
        ESignDocument doc = fetchLiveDoc(token.getDocumentId());
        requireOpenForSigning(doc);
        ESignDocument.Signatory signatory = resolveSignatory(doc, token);

        boolean dirty = false;
        LocalDateTime now = LocalDateTime.now();

        // Mark this signatory as having viewed the document (targeted write — see ESignDocUpdates)
        if (signatory != null && signatory.getStatus() == ESignDocument.SignatoryStatus.PENDING) {
            docUpdates.markViewed(doc.getId(), signatory.getId(), now);
            signatory.setStatus(ESignDocument.SignatoryStatus.VIEWED);
            signatory.setViewedAt(now);
            dirty = true;
        }

        // Doc-level: first open transitions PENDING → IN_REVIEW
        if (doc.getStatus() == ESignDocument.Status.PENDING && docUpdates.markInReview(doc.getId(), now)) {
            doc.setStatus(ESignDocument.Status.IN_REVIEW);
            doc.setViewedAt(now);
            dirty = true;
        }

        if (dirty) {
            auditService.log(doc.getId(), token.getClientEmail(),
                    ESignAuditEvent.ActorType.CLIENT,
                    ESignAuditEvent.EventType.DOCUMENT_VIEWED, ip, ua, null);
            esignEvents.viewed(doc, signatory);
        }

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(doc.getId());
        DocumentResponse resp = signerFacing(doc, fields, true);  // include sourcePdf for signing UI
        resp.setCurrentSignatoryId(signatory != null ? signatory.getId() : null);
        // Cloud-stored docs: give the signing client a pre-signed URL for the source PDF.
        resp.setSourcePdfUrl(esignStorage.sourcePresignedUrl(doc));
        return resp;
    }

    // ── Electronic-records-&-signatures consent (ESIGN Act §101(c) / UETA §5) ──

    /**
     * Records the signer's affirmative consent to use electronic records and signatures
     * BEFORE they sign. This is the legal prerequisite under the U.S. ESIGN Act / UETA
     * (and good practice for eIDAS): an immutable {@code CONSENT_ACCEPTED} audit event
     * (with IP / user-agent / timestamp) plus a {@code consentedAt} stamp on the signatory
     * so the consent is part of the tamper-evident record and can be reproduced.
     */
    public DocumentResponse recordConsent(String rawJwt, String ip, String ua) {
        ESignSigningToken token = validateToken(rawJwt);
        ESignDocument doc = fetchLiveDoc(token.getDocumentId());
        requireOpenForSigning(doc);
        ESignDocument.Signatory signatory = resolveSignatory(doc, token);

        LocalDateTime now = LocalDateTime.now();
        if (signatory != null && signatory.getConsentedAt() == null) {
            signatory.setConsentedAt(now);
            docUpdates.markConsented(doc.getId(), signatory.getId(), now);
        }
        auditService.log(doc.getId(), token.getClientEmail(),
                ESignAuditEvent.ActorType.CLIENT,
                ESignAuditEvent.EventType.CONSENT_ACCEPTED, ip, ua,
                Map.of("consent", "Agreed to use electronic records and signatures",
                       "signatory", signatory != null ? signatory.getEmail() : doc.getClientEmail()));

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(doc.getId());
        DocumentResponse resp = signerFacing(doc, fields, true);
        resp.setCurrentSignatoryId(signatory != null ? signatory.getId() : null);
        resp.setSourcePdfUrl(esignStorage.sourcePresignedUrl(doc));
        return resp;
    }

    // ── Source PDF bytes (same-origin, token-authorized) ─────────────────────

    /**
     * Returns the source (unsigned) PDF bytes for the signing UI, authorized by the signing token.
     * Served same-origin so the signer's browser can render cloud-stored PDFs page-by-page without
     * needing bucket CORS (a cross-origin pre-signed URL fails to load in pdf.js otherwise).
     */
    public byte[] getSourcePdfBytes(String rawJwt) {
        ESignSigningToken token = validateToken(rawJwt);
        ESignDocument doc = fetchLiveDoc(token.getDocumentId());
        requireOpenForSigning(doc);
        return esignStorage.resolveSourceBytes(doc);
    }

    // ── Read-only view (CC recipients) ───────────────────────────────────────

    /**
     * Returns document metadata + fields for a read-only viewer, authorized by a view token.
     * No signing is possible with a view token. Used by CC recipients' "view document" links.
     */
    public DocumentResponse openForView(String rawViewJwt) {
        ESignDocument doc = docForView(rawViewJwt);
        String docId = doc.getId();
        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return signerFacing(doc, fields, false);
    }

    /**
     * Returns the PDF bytes for the read-only viewer: the signed PDF once COMPLETED, otherwise the
     * source PDF. Served same-origin so cloud-stored PDFs render without bucket CORS.
     */
    public byte[] getViewPdfBytes(String rawViewJwt) {
        ESignDocument doc = docForView(rawViewJwt);
        return doc.getStatus() == ESignDocument.Status.COMPLETED
                ? esignStorage.resolveSignedBytes(doc)
                : esignStorage.resolveSourceBytes(doc);
    }

    /**
     * Resolves a view link to its document. Links stop working when the document is cancelled
     * or when its view links were revoked after the link was issued.
     */
    private ESignDocument docForView(String rawViewJwt) {
        ESignTokenService.ViewToken vt = tokenService.validateViewToken(rawViewJwt)
                .orElseThrow(() -> new SecurityException("Invalid or expired view link"));
        ESignDocument doc = fetchLiveDoc(vt.documentId());
        if (doc.getStatus() == ESignDocument.Status.CANCELLED)
            throw new SecurityException("This document was cancelled by the sender.");
        LocalDateTime revokedAt = doc.getViewLinksRevokedAt();
        if (revokedAt != null && (vt.issuedAt() == null || !vt.issuedAt().isAfter(revokedAt)))
            throw new SecurityException("This view link has been revoked by the sender.");
        return doc;
    }

    // ── Sign a single field ──────────────────────────────────────────────────

    public DocumentResponse.FieldResponse signField(String rawJwt,
                                                     String fieldId,
                                                     SignFieldRequest req,
                                                     String ip, String ua) {
        ESignSigningToken token = validateToken(rawJwt);

        ESignSignatureField field = fieldRepo.findById(fieldId)
                .orElseThrow(() -> new IllegalArgumentException("Field not found: " + fieldId));

        if (!field.getDocumentId().equals(token.getDocumentId()))
            throw new SecurityException("Field does not belong to the document in this token");

        // Creator pre-filled fields are read-only to signers.
        if (field.getFilledBy() == ESignSignatureField.FilledBy.CREATOR)
            throw new SecurityException("This field is pre-filled by the sender and cannot be signed");

        ESignDocument doc = fetchLiveDoc(token.getDocumentId());
        requireOpenForSigning(doc);

        // A signatory may only sign fields assigned to them. An unassigned field belongs to the
        // first signatory — the same rule fieldsForSignatory() uses when validating submission
        // (legacy single-signer tokens carry no signatoryId and stay unrestricted).
        if (token.getSignatoryId() != null && doc.getSignatories() != null && !doc.getSignatories().isEmpty()) {
            String owner = field.getSignatoryId() != null
                    ? field.getSignatoryId()
                    : doc.getSignatories().get(0).getId();
            if (!token.getSignatoryId().equals(owner))
                throw new SecurityException("This field belongs to a different signatory");
        }
        resolveSignatory(doc, token);   // refuses a removed signer before anything is saved

        ESignSignatureField.SigningMethod method = validateFieldValue(field, req);
        field.setValue(req.getValue());
        field.setSigningMethod(method);
        field.setSignedAt(LocalDateTime.now());
        field.setSignedTimeZone(req.getTimeZone());   // signer's browser timezone, for display
        if (req.getFontSize() != null && req.getFontSize() > 0)
            field.setFontSize(req.getFontSize());     // signer's font-size override for TEXT/DATE
        fieldRepo.save(field);

        auditService.logAsync(token.getDocumentId(), token.getClientEmail(),
                ESignAuditEvent.ActorType.CLIENT,
                ESignAuditEvent.EventType.FIELD_SIGNED, ip, ua,
                Map.of("fieldId", fieldId, "method", req.getSigningMethod()));

        // Resolve the field owner's display name for the signature caption.
        ESignDocument.Signatory signatory = resolveSignatory(doc, token);
        String signerName = signatory != null ? signatory.getName() : doc.getClientName();

        return DocumentResponse.FieldResponse.from(field, signerName);
    }

    // ── Submit all signatures ────────────────────────────────────────────────

    public DocumentResponse submitDocument(String rawJwt, String ip, String ua) {
        ESignSigningToken token = validateToken(rawJwt);
        ESignDocument doc = fetchLiveDoc(token.getDocumentId());
        requireOpenForSigning(doc);
        ESignDocument.Signatory signatory = resolveSignatory(doc, token);

        List<ESignSignatureField> allFields =
                fieldRepo.findByDocumentIdOrderByPageAscYAsc(doc.getId());

        // Validate THIS signatory's required fields are signed (others may still be pending)
        List<ESignSignatureField> myFields = fieldsForSignatory(doc, allFields, signatory);
        // A document with nothing for this signer can't be "signed" (older bulk sends had no fields).
        if (myFields.isEmpty())
            throw new IllegalStateException(
                    "There is nothing for you to sign on this document. Please contact the sender.");
        List<String> unsigned = myFields.stream()
                .filter(f -> f.isRequired() && !isFilled(f))
                .map(f -> f.getLabel() != null ? f.getLabel() : f.getId())
                .toList();

        if (!unsigned.isEmpty())
            throw new IllegalStateException("Required fields not signed: " + unsigned);

        // Consume this signatory's token + mark them signed
        LocalDateTime signedAt = LocalDateTime.now();
        if (signatory != null) {
            // Conditional on not REMOVED: if the sender removed them a moment ago, the removal wins.
            if (!docUpdates.markSigned(doc.getId(), signatory.getId(), signedAt))
                throw new SigningLinkException(SigningLinkException.Reason.REMOVED, REMOVED_MESSAGE);
            signatory.setStatus(ESignDocument.SignatoryStatus.SIGNED);
            signatory.setSignedAt(signedAt);
        }
        tokenService.markUsed(token.getJti());

        auditService.log(doc.getId(), token.getClientEmail(),
                ESignAuditEvent.ActorType.CLIENT,
                ESignAuditEvent.EventType.DOCUMENT_SUBMITTED, ip, ua,
                Map.of("fieldsSigned", myFields.stream().filter(f -> f.getValue() != null).count()));

        // Decided against the database, not this request's stale copy: when signers submit at the
        // same moment exactly one of them sees "everyone has signed" and finalizes.
        ESignDocument result = docUpdates.completeIfAllSigned(doc.getId(), signedAt);
        if (result != null) {
            esignEvents.signed(result, signatory);   // after the status change, so the payload is current
            // Stamp ALL signatories' fields into the final PDF + send completion emails
            finalizeDocumentAsync(result, allFields, ip, ua);
        } else {
            docUpdates.markPartiallySigned(doc.getId());
            result = fetchDoc(doc.getId());
            esignEvents.signed(result, signatory);
            // Sequential mode: hand the document to the next signatory in order
            if (result.getStatus() == ESignDocument.Status.PARTIALLY_SIGNED
                    && result.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) {
                inviteNextSignatory(result, ip, ua);
            }
        }

        return signerFacing(result, allFields, false);
    }

    // ── Async finalization ───────────────────────────────────────────────────

    /** Max automatic finalization retries before the scheduler gives up (manual retry still works). */
    public static final int MAX_FINALIZE_ATTEMPTS = 5;

    @Async
    public void finalizeDocumentAsync(ESignDocument doc,
                                       List<ESignSignatureField> fields,
                                       String ip, String ua) {
        doFinalize(doc, fields, ip, ua);
    }

    /**
     * Re-runs finalization for a document that submitted but never reached COMPLETED (e.g. the async
     * finalize threw on a transient cloud-storage error). Safe to call repeatedly — a no-op once the
     * document is COMPLETED. Used by the manual "Finalize now" action and the retry scheduler.
     *
     * @param manual when true, resets the attempt counter so a human retry is never blocked by the cap
     * @return true if the document is COMPLETED after this call
     */
    public boolean retryFinalization(ESignDocument doc, String ip, String ua, boolean manual) {
        if (doc.getStatus() == ESignDocument.Status.COMPLETED) return true;
        if (doc.getStatus() != ESignDocument.Status.SIGNED) {
            throw new IllegalStateException(
                    "Only a fully-signed document can be finalized (this one is " + doc.getStatus() + ").");
        }
        if (manual) { doc.setFinalizeAttempts(0); docUpdates.resetFinalizeAttempts(doc.getId()); }
        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(doc.getId());
        return doFinalize(doc, fields, ip, ua);
    }

    /** Runs the finalize body; on failure records the error + attempt count so the doc isn't silently stranded. */
    private boolean doFinalize(ESignDocument doc,
                               List<ESignSignatureField> fields,
                               String ip, String ua) {
        try {
            // Resolve the creator (sender) for the audit report + completion emails.
            var creatorOpt = userRepo.findById(doc.getCreatedBy());
            String creatorEmail = creatorOpt.map(u -> u.getEmail()).orElse(null);
            String creatorName  = creatorOpt
                    .map(u -> ((u.getFirstName() != null ? u.getFirstName() : "") + " "
                             + (u.getLastName()  != null ? u.getLastName()  : "")).trim())
                    .filter(s -> !s.isBlank())
                    .orElse(null);

            // 1. Stamp signatures onto the source PDF (fetched from cloud or legacy bytes)
            byte[] sourceBytes = esignStorage.resolveSourceBytes(doc);
            byte[] signedBytes = pdfService.stampSignatures(doc, sourceBytes, withoutRemovedSigners(doc, fields), creatorName, creatorEmail);
            String hash = pdfService.sha256Hex(signedBytes);

            // 2. Upload the signed PDF to cloud storage; keep only the reference.
            String signedFileId = esignStorage.storeSignedPdf(doc, signedBytes);
            LocalDateTime completedAt = LocalDateTime.now();
            // Only while still SIGNED: a concurrent finalize (async + retry/manual) or a cancel wins once.
            if (!docUpdates.markCompleted(doc.getId(), signedFileId, hash, completedAt)) {
                log.info("Finalize for doc {} skipped — already completed or no longer SIGNED", doc.getId());
                return fetchDoc(doc.getId()).getStatus() == ESignDocument.Status.COMPLETED;
            }
            doc.setSignedFileId(signedFileId);
            doc.setSignedPdfHash(hash);
            doc.setStatus(ESignDocument.Status.COMPLETED);
            doc.setCompletedAt(completedAt);
            doc.setFinalizeError(null);
            esignEvents.completed(doc);

            auditService.log(doc.getId(), "SYSTEM",
                    ESignAuditEvent.ActorType.SYSTEM,
                    ESignAuditEvent.EventType.PDF_GENERATED, ip, ua,
                    Map.of("signedPdfHash", hash));

            // 2. Send completion emails and record who was notified (per-recipient status).
            var notifications = emailService.sendCompletionEmails(doc, creatorEmail, creatorName, signedBytes);
            doc.setCompletionNotifications(notifications);
            docUpdates.setCompletionNotifications(doc.getId(), notifications);
            auditService.log(doc.getId(), "SYSTEM",
                    ESignAuditEvent.ActorType.SYSTEM,
                    ESignAuditEvent.EventType.COMPLETION_EMAIL_SENT, ip, ua,
                    Map.of("recipients", notifications.size()));
            return true;

        } catch (Exception e) {
            log.error("PDF finalization failed for doc {}: {}", doc.getId(), e.getMessage(), e);
            errorReporter.reportJob("E-sign document finalization", e, doc.getOrgId());
            // Record the failure so the document isn't silently stranded at SIGNED — it stays
            // retryable (manual "Finalize now" + the retry scheduler) and the error is visible.
            try {
                docUpdates.recordFinalizeFailure(doc.getId(), e.getMessage() != null
                        ? (e.getMessage().length() > 500 ? e.getMessage().substring(0, 500) : e.getMessage())
                        : e.getClass().getSimpleName());
            } catch (Exception ignore) { /* best-effort */ }
            return false;
        }
    }

    // ── Post-submission: client attachment upload ───────────────────────────

    private static final int  MAX_ATTACHMENTS = 5;
    private static final long MAX_FILE_BYTES  = 10 * 1024 * 1024L; // 10 MB

    /**
     * Allows the client to upload a supporting document after signing.
     * The signing JWT must still be cryptographically valid (not expired), but it is
     * allowed to have been already "used" (i.e. after submission).
     *
     * @return the metadata of the stored attachment (without file bytes)
     */
    public ESignDocument.ClientAttachment uploadAttachment(String rawJwt,
                                                           MultipartFile file,
                                                           String ip) throws IOException {
        // Resolve document ID from token (skips "used" check)
        String docId = tokenService.extractDocumentIdFromToken(rawJwt)
                .orElseThrow(() -> new SecurityException("Invalid or expired signing token"));

        ESignDocument doc = fetchLiveDoc(docId);

        // This path accepts used/revoked links (uploads come after submitting), so check removal here.
        requireLinkHolderNotRemoved(doc, rawJwt);

        // Creator must have enabled client uploads for this document
        if (!doc.isAllowClientUpload()) {
            throw new IllegalStateException("Client document upload is not enabled for this document");
        }

        // Document must have been submitted
        if (doc.getStatus() == ESignDocument.Status.DRAFT
         || doc.getStatus() == ESignDocument.Status.PENDING
         || doc.getStatus() == ESignDocument.Status.IN_REVIEW) {
            throw new IllegalStateException("Attachments can only be added after the document has been submitted");
        }
        if (doc.getStatus() == ESignDocument.Status.CANCELLED) {
            throw new IllegalStateException("Cannot add attachments to a cancelled document");
        }

        // Validate limits
        List<ESignDocument.ClientAttachment> existing = doc.getClientAttachments();
        if (existing == null) existing = new ArrayList<>();
        if (existing.size() >= MAX_ATTACHMENTS)
            throw new IllegalStateException("Maximum of " + MAX_ATTACHMENTS + " attachments already reached");

        if (file.isEmpty())
            throw new IllegalArgumentException("Uploaded file is empty");
        if (file.getSize() > MAX_FILE_BYTES)
            throw new IllegalArgumentException("File exceeds the 10 MB size limit");

        // Validate file type against the allowed-types list (if configured for this document)
        List<String> allowedTypes = doc.getAllowedClientUploadFileTypes();
        if (allowedTypes != null && !allowedTypes.isEmpty()) {
            String fileName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "";
            int dotIdx = fileName.lastIndexOf('.');
            String ext = dotIdx >= 0 ? fileName.substring(dotIdx + 1).toLowerCase() : "";
            boolean typeAllowed = allowedTypes.stream()
                    .anyMatch(t -> t.equalsIgnoreCase(ext));
            if (!typeAllowed) {
                String allowedList = String.join(", ", allowedTypes);
                throw new IllegalArgumentException(
                        "File type '" + (ext.isEmpty() ? "(unknown)" : "." + ext) +
                        "' is not supported. Allowed types: " + allowedList);
            }
        }

        // Who is uploading: the signer this link belongs to (used to be always signer #1).
        String uploaderEmail = tokenService.peekSigningToken(rawJwt)
                .map(ESignTokenService.TokenPeek::email).orElse(doc.getClientEmail());
        String uploaderSignatoryId = doc.getSignatories() == null ? null : doc.getSignatories().stream()
                .filter(s -> s.getEmail() != null && s.getEmail().equalsIgnoreCase(uploaderEmail))
                .map(ESignDocument.Signatory::getId).findFirst().orElse(null);

        // Store the file; the document keeps only metadata + the file id
        String fileId = esignStorage.storeAttachment(doc, file.getBytes(), file.getOriginalFilename(),
                file.getContentType(), "signer:" + uploaderEmail);
        ESignDocument.ClientAttachment attachment = ESignDocument.ClientAttachment.builder()
                .id(UUID.randomUUID().toString())
                .fileName(file.getOriginalFilename())
                .contentType(file.getContentType())
                .fileId(fileId)
                .fileSize(file.getSize())
                .uploadedAt(LocalDateTime.now())
                .uploadedFromIp(ip)
                .uploadedByEmail(uploaderEmail)
                .signatoryId(uploaderSignatoryId)
                .build();

        // Atomic append — a whole-document save here used to race with finalization and wipe it.
        docUpdates.addAttachment(docId, attachment);

        auditService.logAsync(docId, uploaderEmail,
                ESignAuditEvent.ActorType.CLIENT,
                ESignAuditEvent.EventType.CLIENT_ATTACHMENT_UPLOADED, ip, null,
                Map.of("fileName",    attachment.getFileName(),
                       "fileSize",    attachment.getFileSize(),
                       "contentType", attachment.getContentType() != null ? attachment.getContentType() : "unknown",
                       "attachmentId", attachment.getId()));

        log.info("Client attachment '{}' ({} bytes) uploaded for doc '{}'",
                attachment.getFileName(), attachment.getFileSize(), docId);

        // Return metadata only (strip bytes to avoid sending full payload back)
        return ESignDocument.ClientAttachment.builder()
                .id(attachment.getId())
                .fileName(attachment.getFileName())
                .contentType(attachment.getContentType())
                .fileSize(attachment.getFileSize())
                .uploadedAt(attachment.getUploadedAt())
                .build();
    }

    /**
     * Returns the raw bytes of a client attachment for download.
     * Accessible by the client (via signing JWT) and by the creator (via the creator service).
     */
    public ESignDocument.ClientAttachment getClientAttachment(String rawJwt, String attachmentId) {
        String docId = tokenService.extractDocumentIdFromToken(rawJwt)
                .orElseThrow(() -> new SecurityException("Invalid or expired signing token"));

        ESignDocument doc = fetchLiveDoc(docId);
        requireLinkHolderNotRemoved(doc, rawJwt);   // accepts used/revoked links, so check here
        return doc.getClientAttachments().stream()
                .filter(a -> attachmentId.equals(a.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Attachment not found: " + attachmentId));
    }

    // ── Public verify ────────────────────────────────────────────────────────

    /**
     * Result of a public verification: the document metadata plus a live integrity check.
     * {@code storedHash} is the SHA-256 recorded when the PDF was finalized; {@code computedHash}
     * is re-derived here from the stored PDF bytes; {@code integrityVerified} is true only when the
     * two match (i.e. the file on storage has not been altered since signing).
     */
    public record VerificationResult(DocumentResponse document,
                                     String storedHash,
                                     String computedHash,
                                     boolean integrityVerified,
                                     boolean pdfAvailable) {}

    /**
     * Verifies a completed document for the public verification page. No authentication needed —
     * the document ID is the access key. Unlike a metadata-only lookup, this RE-HASHES the stored
     * signed PDF and compares it to the recorded hash, so the result reflects true intactness of the
     * file rather than merely echoing a stored value.
     */
    public VerificationResult verifyDocumentIntegrity(String docId) {
        ESignDocument doc = docRepo.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found"));

        if (doc.getStatus() != ESignDocument.Status.COMPLETED)
            throw new IllegalStateException("Document is not yet completed");

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        DocumentResponse dr = signerFacing(doc, fields, false);

        String storedHash = doc.getSignedPdfHash();
        String computedHash = null;
        boolean pdfAvailable = false;
        try {
            byte[] signedBytes = esignStorage.resolveSignedBytes(doc);
            if (signedBytes != null && signedBytes.length > 0) {
                computedHash = pdfService.sha256Hex(signedBytes);
                pdfAvailable = true;
            }
        } catch (Exception e) {
            // Storage unreachable / legacy doc with no signed bytes — report as "could not verify"
            // rather than failing the whole request; integrityVerified stays false.
            log.warn("Verify: could not resolve signed PDF for doc {}: {}", docId, e.getMessage());
        }

        boolean integrityVerified = pdfAvailable
                && storedHash != null && !storedHash.isBlank()
                && storedHash.equalsIgnoreCase(computedHash);

        return new VerificationResult(dr, storedHash, computedHash, integrityVerified, pdfAvailable);
    }

    // ── Reminder subscription (signer-facing opt-out from the email) ───────────

    /** Result of an unsubscribe/resubscribe action, for the confirmation page. */
    public record ReminderSubscription(String documentTitle, String email, boolean optedOut) {}

    /**
     * Turns reminder emails on/off for the signer identified by the signing token (works even if the
     * token has expired or was already used — decoded via a signature-only peek). Affects only this
     * signer on this document; they can still open and sign, and can re-enable from the same link.
     */
    public ReminderSubscription setReminderSubscription(String rawJwt, boolean optOut, String ip, String ua) {
        var peek = tokenService.peekSigningToken(rawJwt)
                .orElseThrow(() -> new SigningLinkException(SigningLinkException.Reason.INVALID,
                        "This link isn't valid."));
        ESignDocument doc = docRepo.findById(peek.documentId())
                .orElseThrow(() -> new SigningLinkException(SigningLinkException.Reason.INVALID,
                        "This link isn't valid."));

        ESignDocument.Signatory sig = doc.getSignatories() == null ? null
                : doc.getSignatories().stream()
                      .filter(s -> s.getEmail() != null && s.getEmail().equalsIgnoreCase(peek.email()))
                      .findFirst().orElse(null);
        if (sig == null)
            throw new SigningLinkException(SigningLinkException.Reason.INVALID, "This link isn't valid.");

        if (sig.isRemindersOptedOut() != optOut) {
            sig.setRemindersOptedOut(optOut);
            docUpdates.setRemindersOptedOut(doc.getId(), sig.getId(), optOut);
            auditService.log(doc.getId(), sig.getEmail(),
                    ESignAuditEvent.ActorType.CLIENT,
                    ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                    Map.of("action", optOut ? "REMINDERS_UNSUBSCRIBED" : "REMINDERS_RESUBSCRIBED",
                           "signatory", sig.getEmail()));
        }
        return new ReminderSubscription(doc.getTitle(), sig.getEmail(), optOut);
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Signing actions are only allowed while the document is out for signature. A valid,
     * unused token is not enough on its own: tokens of legacy cancelled documents were never
     * revoked, and the expiry scheduler only runs hourly.
     */
    private void requireOpenForSigning(ESignDocument doc) {
        if (doc.getStatus() == null) {
            throw new SigningLinkException(SigningLinkException.Reason.INVALID, "This signing link isn't valid.");
        }
        switch (doc.getStatus()) {
            case PENDING, IN_REVIEW, PARTIALLY_SIGNED -> { /* open */ }
            case CANCELLED -> throw new SigningLinkException(SigningLinkException.Reason.CANCELLED,
                    "This document was cancelled by the sender.");
            case EXPIRED -> throw new SigningLinkException(SigningLinkException.Reason.EXPIRED,
                    "This signing link has expired.");
            case SIGNED, COMPLETED -> throw new SigningLinkException(SigningLinkException.Reason.ALREADY_SIGNED,
                    "This document has already been signed.");
            default -> throw new SigningLinkException(SigningLinkException.Reason.INVALID,
                    "This signing link isn't valid.");
        }
        if (doc.getTokenExpiresAt() != null && doc.getTokenExpiresAt().isBefore(LocalDateTime.now())) {
            throw new SigningLinkException(SigningLinkException.Reason.EXPIRED, "This signing link has expired.");
        }
    }

    private ESignSigningToken validateToken(String rawJwt) {
        return tokenService.validateSigningToken(rawJwt)
                .orElseThrow(() -> classifySigningFailure(rawJwt));
    }

    /**
     * Turns a failed token validation into a specific, user-facing reason by decoding the
     * document from the (possibly expired) token and inspecting its state — so the signing
     * page can say "expired", "already signed", "cancelled" or "invalid" with a clear next step.
     */
    private SigningLinkException classifySigningFailure(String rawJwt) {
        var peek = tokenService.peekSigningToken(rawJwt).orElse(null);
        if (peek == null || peek.documentId() == null) {
            return new SigningLinkException(SigningLinkException.Reason.INVALID,
                    "This signing link isn't valid.");
        }
        ESignDocument doc = docRepo.findById(peek.documentId()).orElse(null);
        if (doc == null) {
            return new SigningLinkException(SigningLinkException.Reason.INVALID,
                    "This signing link isn't valid.");
        }
        if (doc.getStatus() == null) {
            return new SigningLinkException(SigningLinkException.Reason.INVALID, "This signing link isn't valid.");
        }
        // Removed by the sender: say so plainly, whatever state the document is in.
        if (peek.email() != null && doc.getSignatories() != null && doc.getSignatories().stream().anyMatch(x ->
                peek.email().equalsIgnoreCase(x.getEmail()) && x.getStatus() == ESignDocument.SignatoryStatus.REMOVED)) {
            return new SigningLinkException(SigningLinkException.Reason.REMOVED, REMOVED_MESSAGE);
        }

        switch (doc.getStatus()) {
            case CANCELLED:
                return new SigningLinkException(SigningLinkException.Reason.CANCELLED,
                        "This document was cancelled by the sender.");
            case SIGNED:
            case COMPLETED:
                return new SigningLinkException(SigningLinkException.Reason.ALREADY_SIGNED,
                        "This document has already been signed.");
            default:
                // Document is still awaiting signatures — did THIS signer already sign,
                // or did their link simply expire / get superseded?
                boolean alreadySigned = doc.getSignatories() != null && peek.email() != null
                        && doc.getSignatories().stream().anyMatch(s ->
                                peek.email().equalsIgnoreCase(s.getEmail())
                                && s.getStatus() == ESignDocument.SignatoryStatus.SIGNED);
                if (alreadySigned) {
                    return new SigningLinkException(SigningLinkException.Reason.ALREADY_SIGNED,
                            "You have already signed this document.");
                }
                return new SigningLinkException(SigningLinkException.Reason.EXPIRED,
                        "This signing link has expired.");
        }
    }

    /** Resolves the signatory a token belongs to. Returns null for legacy single-signer tokens. */
    private ESignDocument.Signatory resolveSignatory(ESignDocument doc, ESignSigningToken token) {
        if (token.getSignatoryId() == null || doc.getSignatories() == null) return null;
        ESignDocument.Signatory s = doc.getSignatories().stream()
                .filter(x -> token.getSignatoryId().equals(x.getId()))
                .findFirst()
                .orElse(null);
        requireNotRemoved(s);
        return s;
    }

    static final String REMOVED_MESSAGE = "You no longer have access to this document — the sender removed you as a signer.";

    /** For the paths that accept used / revoked links (attachments): refuse a removed signer. */
    private void requireLinkHolderNotRemoved(ESignDocument doc, String rawJwt) {
        String email = tokenService.peekSigningToken(rawJwt).map(ESignTokenService.TokenPeek::email).orElse(null);
        if (email == null || doc.getSignatories() == null) return;
        doc.getSignatories().stream().filter(x -> email.equalsIgnoreCase(x.getEmail())).findFirst()
                .ifPresent(ESignClientService::requireNotRemoved);
    }

    /** A signer the sender removed can't open, consent, fill, submit or upload anything. */
    private static void requireNotRemoved(ESignDocument.Signatory s) {
        if (s != null && s.getStatus() == ESignDocument.SignatoryStatus.REMOVED)
            throw new SigningLinkException(SigningLinkException.Reason.REMOVED, REMOVED_MESSAGE);
    }

    /**
     * Returns the fields a given signatory is responsible for. Legacy documents (or a null
     * signatory) get all fields; otherwise fields are matched by signatoryId, with any
     * unassigned (null) field defaulting to the first signatory.
     */
    private List<ESignSignatureField> fieldsForSignatory(ESignDocument doc,
                                                         List<ESignSignatureField> allFields,
                                                         ESignDocument.Signatory signatory) {
        // Creator pre-filled fields are never a signer's responsibility.
        List<ESignSignatureField> signerFields = allFields.stream()
                .filter(f -> f.getFilledBy() != ESignSignatureField.FilledBy.CREATOR)
                .toList();
        if (signatory == null || signatory.getId() == null
                || doc.getSignatories() == null || doc.getSignatories().isEmpty()) {
            return signerFields;
        }
        String firstId = doc.getSignatories().get(0).getId();
        return signerFields.stream()
                .filter(f -> {
                    String owner = f.getSignatoryId() != null ? f.getSignatoryId() : firstId;
                    return signatory.getId().equals(owner);
                })
                .toList();
    }

    /** SEQUENTIAL mode: issue a token for the next not-yet-signed signatory and email them. */
    /** Sequential mode: hand the document to the next signer (used after a removal too). */
    public void inviteNextSignatoryIfAny(ESignDocument doc, String ip, String ua) {
        if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL && doc.getSignatories() != null)
            inviteNextSignatory(doc, ip, ua);
    }

    private void inviteNextSignatory(ESignDocument doc, String ip, String ua) {
        ESignDocument.Signatory next = doc.getSignatories().stream()
                .sorted(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder))
                .filter(s -> ESignDocument.SignatoryStatus.awaiting(s.getStatus()))
                .findFirst()
                .orElse(null);
        if (next == null) return;

        int validDays = doc.getTokenExpiresAt() != null
                ? (int) Math.max(1, java.time.Duration.between(LocalDateTime.now(), doc.getTokenExpiresAt()).toDays())
                : 7;

        String tokenJwt = tokenService.issueSigningToken(doc, next, validDays);
        if (next.getInvitedAt() == null) next.setInvitedAt(LocalDateTime.now());
        docUpdates.setSignatoryToken(doc.getId(), next);   // persist the new tokenJti on the signatory
        boolean sent = emailService.sendSigningInvitation(doc, next.getName(), next.getEmail(), false, tokenJwt);

        auditService.logAsync(doc.getId(), next.getEmail(),
                ESignAuditEvent.ActorType.SYSTEM,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                sent ? Map.of("sequentialNext", next.getEmail())
                     : Map.of("sequentialNext", next.getEmail(), "error", "invitation email failed"));
        // The document would otherwise stall silently until it expires — tell the sender.
        if (!sent) notifyInviteFailed(doc, next);
    }

    // ── Field value validation ──────────────────────────────────────────────

    static final int MAX_IMAGE_DATA_URL_CHARS = 2_800_000;   // ≈2 MB image as base64
    static final int MAX_TEXT_CHARS = 500;
    private static final java.util.regex.Pattern IMAGE_DATA_URL =
            java.util.regex.Pattern.compile("^data:image/(png|jpe?g);base64,([A-Za-z0-9+/=\\r\\n]+)$");

    /**
     * Rejects values that would break finalization or slip past the required-field check:
     * unknown/missing signing method (was a 500), malformed or oversized images, over-long or
     * control-character text, non-ISO dates, checkbox values other than true/false.
     * A blank value clears the field.
     */
    static ESignSignatureField.SigningMethod validateFieldValue(ESignSignatureField field, SignFieldRequest req) {
        ESignSignatureField.SigningMethod method;
        try {
            method = ESignSignatureField.SigningMethod.valueOf(
                    req.getSigningMethod() == null ? "" : req.getSigningMethod().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Choose how to sign: draw, type or upload.");
        }
        String v = req.getValue();
        if (v == null || v.isBlank()) return method;

        ESignSignatureField.FieldType type = field.getFieldType();
        if (type == ESignSignatureField.FieldType.CHECKBOX) {
            if (!v.equals("true") && !v.equals("false"))
                throw new IllegalArgumentException("A checkbox can only be ticked or unticked.");
            return method;
        }
        if (method == ESignSignatureField.SigningMethod.DRAW || method == ESignSignatureField.SigningMethod.UPLOAD) {
            if (v.length() > MAX_IMAGE_DATA_URL_CHARS)
                throw new IllegalArgumentException("That signature image is too large (max 2 MB).");
            java.util.regex.Matcher m = IMAGE_DATA_URL.matcher(v);
            if (!m.matches())
                throw new IllegalArgumentException("The signature must be a PNG or JPEG image.");
            try { java.util.Base64.getMimeDecoder().decode(m.group(2)); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("The signature image is damaged — please try again."); }
            return method;
        }
        // TYPE
        if (v.length() > MAX_TEXT_CHARS)
            throw new IllegalArgumentException("That text is too long (max " + MAX_TEXT_CHARS + " characters).");
        if (v.chars().anyMatch(c -> Character.isISOControl(c)))
            throw new IllegalArgumentException("That text contains characters that can't be used.");
        if (type == ESignSignatureField.FieldType.DATE) {
            try { java.time.LocalDate.parse(v.trim()); }
            catch (java.time.format.DateTimeParseException e) { throw new IllegalArgumentException("Enter a valid date."); }
        }
        return method;
    }

    /** A required field counts as filled when it has a value — a checkbox only when ticked. */
    static boolean isFilled(ESignSignatureField f) {
        if (f.getValue() == null || f.getValue().isBlank()) return false;
        return f.getFieldType() != ESignSignatureField.FieldType.CHECKBOX || "true".equals(f.getValue());
    }

    /**
     * Fields that belong to a removed signer are left off the signed PDF (unassigned signer fields
     * belong to the first signatory, as everywhere else).
     */
    static List<ESignSignatureField> withoutRemovedSigners(ESignDocument doc, List<ESignSignatureField> fields) {
        if (doc.getSignatories() == null || doc.getSignatories().isEmpty()) return fields;
        java.util.Set<String> removed = new java.util.HashSet<>();
        for (ESignDocument.Signatory x : doc.getSignatories())
            if (x.getStatus() == ESignDocument.SignatoryStatus.REMOVED && x.getId() != null) removed.add(x.getId());
        if (removed.isEmpty()) return fields;
        String firstId = doc.getSignatories().get(0).getId();
        return fields.stream().filter(f -> f.getFilledBy() == ESignSignatureField.FilledBy.CREATOR
                || !removed.contains(f.getSignatoryId() != null ? f.getSignatoryId() : firstId)).toList();
    }

    /**
     * Responses for signers, CC viewers and public verify: signers the sender removed — and their
     * fields — are left out, so co-signers see neither the person nor the removal reason. (The
     * creator's own document view keeps them, marked removed.)
     */
    private static DocumentResponse signerFacing(ESignDocument doc, List<ESignSignatureField> fields, boolean includePdf) {
        DocumentResponse r = DocumentResponse.from(doc, withoutRemovedSigners(doc, fields), includePdf);
        if (r.getSignatories() != null && r.getSignatories().stream().anyMatch(x -> "REMOVED".equals(x.getStatus()))) {
            var kept = r.getSignatories().stream().filter(x -> !"REMOVED".equals(x.getStatus()))
                    .sorted(java.util.Comparator.comparingInt(DocumentResponse.SignatoryResponse::getSigningOrder)).toList();
            r.setSignatories(kept);
            // clientName/clientEmail mirror the first signer — never a removed one (e.g. on public verify).
            if (!kept.isEmpty() && r.getClientEmail() != null && kept.stream().noneMatch(x -> r.getClientEmail().equalsIgnoreCase(x.getEmail()))) {
                r.setClientName(kept.get(0).getName());
                r.setClientEmail(kept.get(0).getEmail());
            }
        }
        return r;
    }

    /** In-app notice to the sender that the next signer's invitation couldn't be emailed. */
    private void notifyInviteFailed(ESignDocument doc, ESignDocument.Signatory next) {
        try {
            String who = next.getName() != null && !next.getName().isBlank() ? next.getName() : next.getEmail();
            notificationService.notify(doc.getOrgId(), doc.getCreatedBy(), "esign.invite.failed",
                    "Couldn't email the next signer (" + who + ") for \"" + doc.getTitle()
                            + "\". Open the document and use Resend.",
                    "/esign/" + doc.getId());
        } catch (Exception e) {
            log.warn("Could not notify sender about failed invite for doc {}: {}", doc.getId(), e.getMessage());
        }
    }

    /**
     * {@link #fetchDoc} for everything a signing / view link can do: a deactivated or deleted
     * organisation's documents can no longer be opened, signed or downloaded through a link
     * (its users and API keys are already blocked; links were the gap).
     */
    private ESignDocument fetchLiveDoc(String docId) {
        ESignDocument doc = fetchDoc(docId);
        if (!orgAccess.orgUsable(doc.getOrgId()))
            throw new SigningLinkException(SigningLinkException.Reason.INVALID,
                    "This document is no longer available.");
        return doc;
    }

    private ESignDocument fetchDoc(String docId) {
        return docRepo.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + docId));
    }
}
