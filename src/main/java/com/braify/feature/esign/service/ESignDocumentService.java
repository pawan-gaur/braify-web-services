package com.braify.feature.esign.service;

import com.braify.feature.esign.dto.BulkBatchResponse;
import com.braify.feature.esign.dto.BulkCreateDocumentRequest;
import com.braify.feature.esign.dto.BulkCreateDocumentResponse;
import com.braify.feature.esign.dto.BulkDocumentResult;
import com.braify.feature.esign.dto.CreateDocumentRequest;
import com.braify.feature.esign.dto.DocumentResponse;
import com.braify.feature.esign.dto.FieldPlacementRequest;
import com.braify.feature.esign.dto.PageResponse;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.quota.service.QuotaService;
import com.braify.feature.esign.model.ESignAuditEvent;
import com.braify.feature.esign.model.ESignBulkBatch;
import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.storage.model.StoragePurpose;
import com.braify.feature.storage.model.StoredFile;
import com.braify.feature.storage.service.StorageService;
import com.braify.feature.esign.model.ESignSignatureField;
import com.braify.feature.pdf.model.Template;
import com.braify.feature.esign.repository.ESignBulkBatchRepository;
import com.braify.feature.esign.repository.ESignDocumentRepository;
import com.braify.feature.esign.repository.ESignSignatureFieldRepository;
import com.braify.feature.esign.model.EsignReminderPolicy;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.pdf.repository.TemplateRepository;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.security.UserDetailsImpl;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Pattern;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ESignDocumentService {

    private final ESignDocumentRepository       docRepo;
    private final ESignEvents                   esignEvents;
    private final ESignBulkBatchRepository      batchRepo;
    private final ESignSignatureFieldRepository fieldRepo;
    private final com.braify.security.OrgFeatureAccessService orgAccess;
    private final ESignDocUpdates docUpdates;
    private final TemplateRepository            templateRepo;
    private final com.braify.feature.pdf.service.PdfGenerationService pdfGenerationService;
    private final ESignTokenService             tokenService;
    private final ESignEmailService             emailService;
    private final ESignSmsService               smsService;
    private final ESignAuditService             auditService;
    private final AuditLogService               auditLogService;
    private final QuotaService                  quotaService;
    private final ESignStorageService           esignStorage;
    private final StorageService                storageService;
    private final ESignClientService            clientService;
    private final OrgContactService             contactService;
    private final AppUserRepository             userRepo;
    private final OrganizationRepository        orgRepo;
    private final MongoTemplate                 mongoTemplate;
    private final ESignSendFanOut               sendFanOut;

    // ── Create ──────────────────────────────────────────────────────────────

    /** Public entry point for single-sign document creation (no batch link unless req.bulkBatchId is set). */
    public DocumentResponse createDocument(CreateDocumentRequest req,
                                           UserDetailsImpl principal,
                                           String ip,
                                           String ua) {
        return createDocument(req, req.getBulkBatchId(), principal, ip, ua);
    }

    /** Internal entry point used by bulk processing to attach a batch ID. */
    private DocumentResponse createDocument(CreateDocumentRequest req,
                                            String bulkBatchId,
                                            UserDetailsImpl principal,
                                            String ip,
                                            String ua) {
        // Validate everything cheap BEFORE rendering anything (a template render is real work).
        // E-sign PDFs are stored in the org's cloud bucket (not embedded in Mongo).
        if (!esignStorage.isCloudConfigured(principal.getOrgId())) {
            throw new IllegalStateException("Cloud storage is not configured for this organisation. " +
                    "Configure it under Settings → Cloud Storage before creating e-sign documents.");
        }
        // Build the signatory list (always ≥1). Single-signer/bulk requests derive one
        // signatory from the client fields; multi-party requests use req.signatories.
        List<ESignDocument.Signatory> signatories = buildSignatories(req);

        byte[] pdfBytes;
        StoredFile uploadedSource = null;   // set when the PDF was uploaded first and passed by id

        if ("UPLOAD".equalsIgnoreCase(req.getSourceType())) {
            if (req.getSourceFileId() != null && !req.getSourceFileId().isBlank()) {
                uploadedSource = storageService.getForUser(
                        req.getSourceFileId(), StoragePurpose.ESIGN_SOURCE, principal.getAppUser());
                pdfBytes = storageService.read(uploadedSource);
            } else if (req.getPdfBase64() != null && !req.getPdfBase64().isBlank()) {
                pdfBytes = decodeBase64Pdf(req.getPdfBase64());
            } else {
                throw new IllegalArgumentException("sourceFileId or pdfBase64 is required for UPLOAD source type");
            }
            if (!isPdf(pdfBytes)) throw new IllegalArgumentException("The uploaded file is not a PDF");

        } else if ("TEMPLATE".equalsIgnoreCase(req.getSourceType())) {
            if (req.getTemplateId() == null || req.getTemplateId().isBlank())
                throw new IllegalArgumentException("templateId is required for TEMPLATE source type");
            // The template must belong to the caller's organisation (Platform Admins: any).
            boolean platformAdmin = principal.getAppUser().getRole() == AppUser.Role.PLATFORM_ADMIN;
            Template tpl = (platformAdmin
                    ? templateRepo.findByIdAndDeletedFalse(req.getTemplateId())
                    : templateRepo.findByIdAndOrganizationIdAndDeletedFalse(req.getTemplateId(), principal.getOrgId()))
                    .orElseThrow(() -> new IllegalArgumentException("Template not found: " + req.getTemplateId()));
            if (req.getPdfBase64() != null && !req.getPdfBase64().isBlank()) {
                // The builder already rendered the template (via /preview-pdf) — use that PDF.
                pdfBytes = decodeBase64Pdf(req.getPdfBase64());
            } else {
                // API callers that only pass templateId: render it here. Not counted as a generated
                // document — the e-sign send is what counts against the monthly limit.
                try {
                    pdfBytes = pdfGenerationService.preview(tpl, java.util.Map.of(), null);
                } catch (com.braify.feature.quota.exception.QuotaExceededException e) {
                    throw e;
                } catch (Exception e) {
                    throw new IllegalStateException("Could not render template '" + tpl.getName() + "' to PDF: " + e.getMessage(), e);
                }
            }
        } else {
            throw new IllegalArgumentException("sourceType must be UPLOAD or TEMPLATE");
        }

        // Inherit allowClientUpload and allowedClientUploadFileTypes from the parent batch
        boolean allowClientUpload = false;
        List<String> allowedClientUploadFileTypes = List.of();
        if (bulkBatchId != null && !bulkBatchId.isBlank()) {
            ESignBulkBatch parentBatch = batchRepo.findById(bulkBatchId).orElse(null);
            if (parentBatch != null) {
                allowClientUpload = parentBatch.isAllowClientUpload();
                allowedClientUploadFileTypes = parentBatch.getAllowedClientUploadFileTypes() != null
                        ? parentBatch.getAllowedClientUploadFileTypes() : List.of();
            }
        }

        ESignDocument.Signatory primary = signatories.get(0);   // mirrored into clientEmail/clientName
        ESignDocument.SigningMode signingMode = parseSigningMode(req.getSigningMode());

        ESignDocument doc = ESignDocument.builder()
                .createdBy(principal.getId())
                .orgId(principal.getOrgId())
                .title(req.getTitle())
                .sourceType(ESignDocument.SourceType.valueOf(req.getSourceType().toUpperCase()))
                .templateId(req.getTemplateId())
                .sourcePdfHash(sha256Hex(pdfBytes))
                .clientEmail(primary.getEmail())
                .clientName(primary.getName())
                .signatories(signatories)
                .signingMode(signingMode)
                .ccEmails(req.getCcEmails())
                .completionCcEmails(req.getCompletionCcEmails())
                .bulkBatchId(bulkBatchId)
                .emailTemplateId(req.getEmailTemplateId())
                .allowClientUpload(allowClientUpload)
                .allowedClientUploadFileTypes(allowedClientUploadFileTypes)
                .status(ESignDocument.Status.DRAFT)
                .build();

        doc = docRepo.save(doc);

        // Keep the source PDF in storage; the document holds only its file id.
        doc.setSourceFileId(uploadedSource != null
                ? esignStorage.adoptSourcePdf(uploadedSource, pdfBytes, doc.getId())
                : esignStorage.storeSourcePdf(principal.getOrgId(), doc.getId(), pdfBytes, principal.getId()));
        doc = docRepo.save(doc);

        // Remember every recipient in the org address book (best-effort; never blocks creation).
        contactService.rememberDocumentRecipients(doc);

        auditService.log(doc.getId(), principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_CREATED, ip, ua,
                Map.of("title", doc.getTitle(), "sourceType", doc.getSourceType().name()));

        // Unified audit log entry (visible in the main Audit Log page)
        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.CREATED, AuditLog.ResourceType.E_SIGN,
                0, Map.of("sourceType", doc.getSourceType().name()),
                principal.getUsername(), principal.getOrgId());

        // Field placements sent with the request (bulk rows always carry them).
        if (req.getFields() != null && !req.getFields().isEmpty()) {
            return saveFields(doc.getId(), req.getFields(), principal, ip, ua);
        }
        return DocumentResponse.from(doc, List.of(), false);
    }

    /**
     * Renders a PDF template with {@code data} and stores it as an e-sign source file, returning its
     * id (bulk e-sign: one call per row, then the row's sourceFileId). The PDF never round-trips
     * through the browser and carries no "PREVIEW" mark; it counts once, when the document is sent.
     */
    public String renderTemplateSource(String templateId, Map<String, Object> data, UserDetailsImpl principal) {
        if (templateId == null || templateId.isBlank()) throw new IllegalArgumentException("templateId is required");
        boolean platformAdmin = principal.getAppUser().getRole() == AppUser.Role.PLATFORM_ADMIN;
        Template tpl = (platformAdmin
                ? templateRepo.findByIdAndDeletedFalse(templateId)
                : templateRepo.findByIdAndOrganizationIdAndDeletedFalse(templateId, principal.getOrgId()))
                .orElseThrow(() -> new IllegalArgumentException("Template not found: " + templateId));
        byte[] pdf;
        try {
            pdf = pdfGenerationService.preview(tpl, data != null ? data : Map.of(), null);
        } catch (Exception e) {
            throw new IllegalStateException("Could not render template '" + tpl.getName() + "': " + e.getMessage(), e);
        }
        return storageService.store(principal.getOrgId(), com.braify.feature.storage.model.StoragePurpose.ESIGN_SOURCE,
                pdf, tpl.getName() + ".pdf", "application/pdf", principal.getId()).getId();
    }

    // ── Bulk Create + Send ───────────────────────────────────────────────────

    /**
     * Creates (and optionally sends) multiple e-sign documents in a single call.
     *
     * <p>Processing is sequential and best-effort: a failure on one row is
     * recorded in the result but does not abort the remaining rows.  If
     * {@code sendImmediately} is {@code true} a quota pre-flight check is run
     * first so the whole batch fails fast before any documents are created.</p>
     *
     * @param bulkReq   list of document requests + send flag
     * @param principal authenticated creator
     * @param ip        client IP (for audit trail)
     * @param ua        User-Agent header (for audit trail)
     * @return per-row results + aggregate counters
     */
    public BulkCreateDocumentResponse createAndSendBulk(
            BulkCreateDocumentRequest bulkReq,
            UserDetailsImpl principal,
            String ip, String ua) {

        List<CreateDocumentRequest> items         = bulkReq.getDocuments();
        int                         totalRequested = items.size();

        // Pre-flight: verify the org has enough quota for the whole batch before
        // creating anything.  This avoids partially-committed state where some
        // documents are created but cannot be sent due to quota exhaustion.
        if (bulkReq.isSendImmediately()) {
            quotaService.checkEsignBulkCapacity(principal.getOrgId(), totalRequested);
        }

        // ── Create a batch record to group the documents ───────────────────
        String batchLabel = (bulkReq.getLabel() != null && !bulkReq.getLabel().isBlank())
                ? bulkReq.getLabel()
                : "Bulk Send – " + LocalDateTime.now().toString().substring(0, 16).replace('T', ' ');

        ESignBulkBatch batch = batchRepo.save(ESignBulkBatch.builder()
                .createdBy(principal.getId())
                .orgId(principal.getOrgId())
                .label(batchLabel)
                .totalRequested(totalRequested)
                .allowClientUpload(bulkReq.isAllowClientUpload())
                .allowedClientUploadFileTypes(bulkReq.getAllowedClientUploadFileTypes() != null
                        ? bulkReq.getAllowedClientUploadFileTypes() : List.of())
                .status(ESignBulkBatch.Status.PROCESSING)
                .build());
        String batchId = batch.getId();

        List<BulkDocumentResult> results = new ArrayList<>(totalRequested);
        int created = 0, sent = 0, failed = 0;

        for (int i = 0; i < items.size(); i++) {
            CreateDocumentRequest item  = items.get(i);
            String                docId = null;

            // ── 1. Create document ─────────────────────────────────────────
            try {
                DocumentResponse doc = createDocument(item, batchId, principal, ip, ua);
                docId = doc.getId();
                created++;
            } catch (Exception e) {
                failed++;
                log.warn("Bulk esign row {}: create failed for '{}' — {}", i, item.getTitle(), e.getMessage());
                results.add(BulkDocumentResult.builder()
                        .rowIndex(i)
                        .title(item.getTitle())
                        .clientEmail(item.getClientEmail())
                        .success(false)
                        .error("Create failed: " + e.getMessage())
                        .build());
                continue;
            }

            // ── 2. Draft-only mode ─────────────────────────────────────────
            if (!bulkReq.isSendImmediately()) {
                results.add(BulkDocumentResult.builder()
                        .rowIndex(i)
                        .title(item.getTitle())
                        .clientEmail(item.getClientEmail())
                        .success(true)
                        .documentId(docId)
                        .status("DRAFT")
                        .build());
                continue;
            }

            // ── 3. Send document ───────────────────────────────────────────
            try {
                DocumentResponse sentDoc = sendDocument(docId, item.getTokenValidDays(), principal, ip, ua);
                sent++;
                results.add(BulkDocumentResult.builder()
                        .rowIndex(i)
                        .title(item.getTitle())
                        .clientEmail(item.getClientEmail())
                        .success(true)
                        .documentId(docId)
                        .status("PENDING")
                        .error(sentDoc.getSendWarning())   // sent, but an invitation email failed
                        .build());
            } catch (Exception e) {
                // Document was created (DRAFT) but send failed — record docId so
                // the caller can retry the send individually.
                failed++;
                log.warn("Bulk esign row {}: send failed for doc '{}' — {}", i, docId, e.getMessage());
                results.add(BulkDocumentResult.builder()
                        .rowIndex(i)
                        .title(item.getTitle())
                        .clientEmail(item.getClientEmail())
                        .success(false)
                        .documentId(docId)
                        .status("DRAFT")
                        .error("Send failed: " + e.getMessage())
                        .build());
            }
        }

        log.info("Bulk e-sign for '{}': requested={} created={} sent={} failed={}",
                principal.getUsername(), totalRequested, created, sent, failed);

        // ── Update batch record with final counters ────────────────────────
        ESignBulkBatch.Status batchStatus = failed == 0 ? ESignBulkBatch.Status.COMPLETED
                : created == 0              ? ESignBulkBatch.Status.FAILED
                : ESignBulkBatch.Status.PARTIAL;

        batch.setTotalCreated(created);
        batch.setTotalSent(sent);
        batch.setTotalFailed(failed);
        batch.setStatus(batchStatus);
        batchRepo.save(batch);

        return BulkCreateDocumentResponse.builder()
                .batchId(batchId)
                .totalRequested(totalRequested)
                .totalCreated(created)
                .totalSent(sent)
                .totalFailed(failed)
                .results(results)
                .build();
    }

    // ── Field Placement ─────────────────────────────────────────────────────

    public DocumentResponse saveFields(String docId,
                                       List<FieldPlacementRequest> requests,
                                       UserDetailsImpl principal,
                                       String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        // Editing is only allowed before anyone signs. Once a signatory has submitted
        // (PARTIALLY_SIGNED / SIGNED / COMPLETED) or the doc is no longer active
        // (EXPIRED / CANCELLED), the fields are frozen.
        if (doc.getStatus() == ESignDocument.Status.PARTIALLY_SIGNED ||
            doc.getStatus() == ESignDocument.Status.SIGNED ||
            doc.getStatus() == ESignDocument.Status.COMPLETED ||
            doc.getStatus() == ESignDocument.Status.EXPIRED ||
            doc.getStatus() == ESignDocument.Status.CANCELLED) {
            throw new IllegalStateException(
                    "This document can no longer be edited (status: " + doc.getStatus() + ").");
        }

        // Fields are replaced wholesale (new ids). Once a signer has started filling them in, that
        // would silently wipe their entries mid-signing — refuse instead.
        if (doc.getStatus() != ESignDocument.Status.DRAFT
                && fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId).stream().anyMatch(f ->
                        f.getFilledBy() != ESignSignatureField.FilledBy.CREATOR
                        && f.getValue() != null && !f.getValue().isBlank())) {
            throw new IllegalStateException(
                    "A signer has already started filling in this document, so its fields can't be changed. "
                    + "Cancel it and send a corrected copy instead.");
        }

        // Default unassigned fields to the first/only signatory.
        List<ESignDocument.Signatory> sigs = doc.getSignatories();
        String defaultSignatoryId = (sigs != null && !sigs.isEmpty()) ? sigs.get(0).getId() : null;

        // Replace all existing fields
        fieldRepo.deleteByDocumentId(docId);

        List<ESignSignatureField> fields = requests.stream()
                .map(r -> {
                    boolean isCreator = "CREATOR".equalsIgnoreCase(r.getFilledBy());
                    ESignSignatureField.ESignSignatureFieldBuilder b = ESignSignatureField.builder()
                            .documentId(docId)
                            .createdBy(principal.getId())
                            // CREATOR fields belong to nobody's signing queue → never defaulted to a signatory.
                            .signatoryId(isCreator ? null
                                    : (r.getSignatoryId() != null && !r.getSignatoryId().isBlank()
                                        ? r.getSignatoryId() : defaultSignatoryId))
                            .page(r.getPage())
                            .x(r.getX()).y(r.getY())
                            .width(r.getWidth()).height(r.getHeight())
                            .fieldType(ESignSignatureField.FieldType.valueOf(r.getFieldType().toUpperCase()))
                            .label(r.getLabel())
                            .required(r.isRequired())
                            .fontSize(r.getFontSize())
                            .filledBy(isCreator ? ESignSignatureField.FilledBy.CREATOR
                                                : ESignSignatureField.FilledBy.SIGNER);
                    // Author-supplied value is baked in now (stamped at finalize alongside signatures).
                    if (isCreator && r.getValue() != null && !r.getValue().isBlank()) {
                        ESignSignatureField.SigningMethod method;
                        try {
                            method = ESignSignatureField.SigningMethod.valueOf(
                                    r.getSigningMethod() != null ? r.getSigningMethod().toUpperCase() : "TYPE");
                        } catch (IllegalArgumentException ex) {
                            method = ESignSignatureField.SigningMethod.TYPE;
                        }
                        b.value(r.getValue())
                         .signingMethod(method)
                         .signedAt(LocalDateTime.now());
                    }
                    return b.build();
                })
                .toList();

        List<ESignSignatureField> saved = fieldRepo.saveAll(fields);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.FIELDS_SAVED, ip, ua,
                Map.of("fieldCount", saved.size()));

        return DocumentResponse.from(doc, saved, false);
    }

    // ── Send to client ──────────────────────────────────────────────────────

    /**
     * A document may only be sent when it has at least one Signature field for a signer and
     * every signatory has at least one field of their own (unassigned signer fields belong to
     * the first signatory, as at signing time). Otherwise signers could "complete" it with one
     * click and nothing would be stamped on the PDF.
     */
    static void assertSignable(ESignDocument doc, List<ESignSignatureField> fields) {
        List<ESignSignatureField> signerFields = fields.stream()
                .filter(f -> f.getFilledBy() != ESignSignatureField.FilledBy.CREATOR)
                .toList();
        if (signerFields.stream().noneMatch(f -> f.getFieldType() == ESignSignatureField.FieldType.SIGNATURE)) {
            throw new IllegalArgumentException("Add at least one Signature field for a signer before sending.");
        }
        List<ESignDocument.Signatory> sigs = doc.getSignatories();
        if (sigs == null || sigs.isEmpty()) return;
        String firstId = sigs.get(0).getId();
        for (ESignDocument.Signatory s : sigs) {
            boolean hasField = signerFields.stream().anyMatch(f ->
                    java.util.Objects.equals(s.getId(), f.getSignatoryId() != null ? f.getSignatoryId() : firstId));
            if (!hasField) {
                String who = s.getName() != null && !s.getName().isBlank() ? s.getName() : s.getEmail();
                throw new IllegalArgumentException(who + " has no fields to sign. Assign at least one field to every signer.");
            }
        }
    }

    public DocumentResponse sendDocument(String docId,
                                         int tokenValidDays,
                                         UserDetailsImpl principal,
                                         String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        // Sending is a one-time step: a document that's already out uses Resend (which doesn't
        // charge quota). Before, a second Send — e.g. after an email-delivery error — charged again.
        if (doc.getStatus() != ESignDocument.Status.DRAFT) {
            throw new IllegalStateException(doc.getStatus() == ESignDocument.Status.COMPLETED
                    || doc.getStatus() == ESignDocument.Status.CANCELLED
                    ? "Document is already " + doc.getStatus()
                    : "This document has already been sent — use Resend to email the signing links again.");
        }

        // Nothing to sign → nothing to send (checked before any quota is charged).
        assertSignable(doc, fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId));

        // Claim the send atomically (a double-click can't send — or charge — twice).
        if (mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(docId).and("status").is(ESignDocument.Status.DRAFT)),
                new org.springframework.data.mongodb.core.query.Update().set("status", ESignDocument.Status.PENDING),
                ESignDocument.class).getModifiedCount() == 0) {
            throw new IllegalStateException("This document has already been sent — use Resend to email the signing links again.");
        }

        // Enforce monthly e-sign quota before sending (one document = one quota unit,
        // regardless of how many signatories it has). Refused → back to DRAFT.
        try {
            quotaService.checkAndIncrementEsign(principal.getOrgId());
        } catch (RuntimeException e) {
            docUpdates.set(docId, Map.of("status", ESignDocument.Status.DRAFT));
            throw e;
        }

        doc.setStatus(ESignDocument.Status.PENDING);
        doc.setSentAt(java.time.LocalDateTime.now());
        doc.setTokenExpiresAt(java.time.LocalDateTime.now().plusDays(tokenValidDays));

        // Issue tokens + send invitations. PARALLEL = everyone now; SEQUENTIAL = first only
        // (the next signatory is invited automatically as each one submits).
        List<ESignDocument.Signatory> sigs = effectiveSignatories(doc);
        List<String> emailFailures = new ArrayList<>();
        if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) {
            ESignDocument.Signatory first = sigs.get(0);
            String token = tokenService.issueSigningToken(doc, first, tokenValidDays);
            if (first.getInvitedAt() == null) first.setInvitedAt(LocalDateTime.now());
            if (!emailService.sendSigningInvitation(doc, first.getName(), first.getEmail(), true, token))
                emailFailures.add(first.getEmail());
        } else {
            // Tokens + signatory mutations stay on this thread; only the provider calls fan out.
            List<java.util.function.Supplier<Boolean>> sends = new ArrayList<>();
            for (int i = 0; i < sigs.size(); i++) {
                ESignDocument.Signatory s = sigs.get(i);
                String token = tokenService.issueSigningToken(doc, s, tokenValidDays);
                if (s.getInvitedAt() == null) s.setInvitedAt(LocalDateTime.now());
                final ESignDocument sendDoc = doc;
                final boolean includeCc = i == 0;
                sends.add(() -> emailService.sendSigningInvitation(sendDoc, s.getName(), s.getEmail(), includeCc, token));
            }
            List<Boolean> results = sendFanOut.runAll(sends);
            for (int i = 0; i < sigs.size(); i++)
                if (!Boolean.TRUE.equals(results.get(i))) emailFailures.add(sigs.get(i).getEmail());
        }
        doc = docRepo.save(doc);   // persists tokenJti set on each signatory

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("clientEmail", doc.getClientEmail(),
                       "signatories", sigs.size(),
                       "signingMode", doc.getSigningMode().name(),
                       "tokenValidDays", tokenValidDays));
        esignEvents.sent(doc);

        // Unified audit log entry
        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.SENT, AuditLog.ResourceType.E_SIGN,
                0, Map.of("clientEmail", doc.getClientEmail()),
                principal.getUsername(), principal.getOrgId());

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        DocumentResponse resp = DocumentResponse.from(doc, fields, false);
        // Surface any invitations the email provider rejected — otherwise a signatory silently
        // never receives their link (commonly an unverified sending domain on the mail provider).
        // The document IS sent (and charged), so this is a warning on a successful response, not an
        // error that invites a second Send.
        if (!emailFailures.isEmpty()) {
            resp.setSendWarning("The document was sent, but the signing invitation could not be emailed to: "
                    + String.join(", ", emailFailures)
                    + ". Verify your email sending domain/provider, then use Resend on the document.");
        }
        return resp;
    }

    /**
     * Manually re-runs finalization (signed-PDF generation + completion emails) for a document that
     * fully signed (status SIGNED) but never reached COMPLETED — e.g. the async finalize failed on a
     * transient cloud-storage error. Resets the auto-retry cap so a person can always retry.
     */
    public DocumentResponse finalizeDocument(String docId, UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        clientService.retryFinalization(doc, ip, ua, true);

        auditLogService.log(docId, doc.getTitle(),
                AuditLog.Action.UPDATED, AuditLog.ResourceType.E_SIGN,
                0, Map.of("action", "MANUAL_FINALIZE"),
                principal.getUsername(), principal.getOrgId());

        ESignDocument fresh = docRepo.findById(docId).orElse(doc);
        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(fresh, fields, false);
    }

    // ── Remove / restore a signatory ────────────────────────────────────────

    /**
     * The sender takes a signer off a document that is out for signing, before that person signs.
     * <ul>
     *   <li>Only a signer who hasn't signed (PENDING / VIEWED); never the last one when nobody has
     *       signed yet (cancel instead).</li>
     *   <li>Their links are revoked and every signing path refuses them; the document disappears
     *       from their signer inbox; they get no completion copy. They are not notified.</li>
     *   <li>Their fields (and anything half-filled) are dropped from the signed PDF; they are left
     *       off the certificate. The removal (and optional reason) is in the audit trail.</li>
     *   <li>Sequential: if it was their turn, the next signer is invited. If everyone left has
     *       signed, the document completes.</li>
     * </ul>
     * Race-safe: the status change is conditional, so a removal and that signer's submit can't
     * both succeed.
     */
    public DocumentResponse removeSignatory(String docId, String signatoryId, String reason,
                                            UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (!ESignDocUpdates.SIGNING_OPEN.contains(doc.getStatus()))
            throw new IllegalStateException("Signers can only be removed while the document is out for signing.");
        List<ESignDocument.Signatory> sigs = doc.getSignatories() == null ? List.of() : doc.getSignatories();
        ESignDocument.Signatory target = sigs.stream().filter(x -> signatoryId.equals(x.getId())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Signatory not found: " + signatoryId));
        if (target.getStatus() == ESignDocument.SignatoryStatus.SIGNED)
            throw new IllegalStateException(nameOf(target) + " has already signed and can't be removed.");
        if (target.getStatus() == ESignDocument.SignatoryStatus.REMOVED)
            throw new IllegalStateException(nameOf(target) + " has already been removed.");
        assertRemovable(sigs, signatoryId);

        boolean wasTheirTurn = doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL
                && currentTurnHolder(sigs).map(t -> signatoryId.equals(t.getId())).orElse(false);
        String cleanReason = reason == null || reason.isBlank() ? null
                : (reason.trim().length() > 500 ? reason.trim().substring(0, 500) : reason.trim());

        LocalDateTime now = LocalDateTime.now();
        if (!docUpdates.removeSignatory(docId, signatoryId, principal.getUsername(), cleanReason, now))
            throw new IllegalStateException("This signer just signed or the document changed — refresh and try again.");

        tokenService.revokeForSignatory(docId, signatoryId);
        clearSignerFieldValues(doc, signatoryId);

        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("signatory", target.getEmail());
        meta.put("name", target.getName());
        if (cleanReason != null) meta.put("reason", cleanReason);
        auditService.log(docId, principal.getUsername(), ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.SIGNATORY_REMOVED, ip, ua, meta);
        auditLogService.log(docId, doc.getTitle(), AuditLog.Action.UPDATED, AuditLog.ResourceType.E_SIGN, 0,
                Map.of("action", "SIGNATORY_REMOVED", "signatory", String.valueOf(target.getEmail())),
                principal.getUsername(), principal.getOrgId());

        // Everyone left has signed → finalize, exactly as when the last person signs.
        ESignDocument completed = docUpdates.completeIfAllSigned(docId, now);
        if (completed != null) {
            // (finalization publishes the "completed" event; nobody "signed" here)
            clientService.finalizeDocumentAsync(completed, fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId), ip, ua);
        } else if (wasTheirTurn) {
            clientService.inviteNextSignatoryIfAny(reload(docId), ip, ua);
        }

        ESignDocument fresh = reload(docId);
        return DocumentResponse.from(fresh, fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId), false);
    }

    /**
     * Undo a removal while the document is still out for signing: the signer gets a fresh link
     * (old ones stay dead). Sequential: they get it when it's their turn — if their position is
     * before the current turn, they become the turn and later signers' links are withdrawn
     * (re-sent when it's their turn again), so the order holds.
     */
    public DocumentResponse restoreSignatory(String docId, String signatoryId,
                                             UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (!ESignDocUpdates.SIGNING_OPEN.contains(doc.getStatus()))
            throw new IllegalStateException("Signers can only be restored while the document is out for signing.");
        if (doc.getTokenExpiresAt() != null && doc.getTokenExpiresAt().isBefore(LocalDateTime.now()))
            throw new IllegalStateException("The signing window has ended — reactivate the document first.");
        if (!docUpdates.restoreSignatory(docId, signatoryId))
            throw new IllegalStateException("This signer isn't removed (or the document changed) — refresh and try again.");

        ESignDocument fresh = reload(docId);
        ESignDocument.Signatory s = fresh.getSignatories().stream().filter(x -> signatoryId.equals(x.getId()))
                .findFirst().orElseThrow();
        boolean sequential = fresh.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL;
        boolean invite = !sequential || currentTurnHolder(fresh.getSignatories())
                .map(t -> signatoryId.equals(t.getId())).orElse(false);

        String warning = null;
        if (invite) {
            if (sequential) {
                // They're the turn again: links already sent to later signers are withdrawn.
                for (ESignDocument.Signatory other : fresh.getSignatories())
                    if (!signatoryId.equals(other.getId()) && ESignDocument.SignatoryStatus.awaiting(other.getStatus()))
                        tokenService.revokeForSignatory(docId, other.getId());
            }
            int days = fresh.getTokenExpiresAt() != null
                    ? (int) Math.max(1, java.time.Duration.between(LocalDateTime.now(), fresh.getTokenExpiresAt()).toDays())
                    : 7;
            String token = tokenService.issueSigningToken(fresh, s, days);
            if (s.getInvitedAt() == null) s.setInvitedAt(LocalDateTime.now());
            docUpdates.setSignatoryToken(docId, s);
            if (!emailService.sendSigningInvitation(fresh, s.getName(), s.getEmail(), false, token))
                warning = nameOf(s) + " was restored, but the signing link couldn't be emailed — use Resend.";
        }

        auditService.log(docId, principal.getUsername(), ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.SIGNATORY_RESTORED, ip, ua,
                Map.of("signatory", String.valueOf(s.getEmail()), "invited", invite));
        auditLogService.log(docId, fresh.getTitle(), AuditLog.Action.UPDATED, AuditLog.ResourceType.E_SIGN, 0,
                Map.of("action", "SIGNATORY_RESTORED", "signatory", String.valueOf(s.getEmail())),
                principal.getUsername(), principal.getOrgId());

        DocumentResponse resp = DocumentResponse.from(reload(docId), fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId), false);
        resp.setSendWarning(warning);
        return resp;
    }

    /** Never leave a document with nobody to sign and no signature: cancel it instead. */
    static void assertRemovable(List<ESignDocument.Signatory> sigs, String signatoryId) {
        boolean othersAwaiting = sigs.stream().anyMatch(x -> !signatoryId.equals(x.getId())
                && ESignDocument.SignatoryStatus.awaiting(x.getStatus()));
        boolean anySigned = sigs.stream().anyMatch(x -> x.getStatus() == ESignDocument.SignatoryStatus.SIGNED);
        if (!othersAwaiting && !anySigned)
            throw new IllegalStateException("This is the only remaining signer — cancel the document instead.");
    }

    /** Sequential turn: the lowest-order signer still expected to sign. */
    static java.util.Optional<ESignDocument.Signatory> currentTurnHolder(List<ESignDocument.Signatory> sigs) {
        return sigs.stream().filter(x -> ESignDocument.SignatoryStatus.awaiting(x.getStatus()))
                .min(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder));
    }

    /** Drops anything the removed signer had filled in (their fields stay, unassigned to anyone signing). */
    private void clearSignerFieldValues(ESignDocument doc, String signatoryId) {
        String firstId = doc.getSignatories().get(0).getId();
        Criteria owner = signatoryId.equals(firstId)
                ? new Criteria().orOperator(Criteria.where("signatoryId").is(signatoryId), Criteria.where("signatoryId").is(null))
                : Criteria.where("signatoryId").is(signatoryId);
        Query q = Query.query(new Criteria().andOperator(
                Criteria.where("documentId").is(doc.getId()),
                Criteria.where("filledBy").ne(ESignSignatureField.FilledBy.CREATOR),
                owner));
        mongoTemplate.updateMulti(q, new org.springframework.data.mongodb.core.query.Update()
                .unset("value").unset("signedAt").unset("signingMethod"), ESignSignatureField.class);
    }

    private static String nameOf(ESignDocument.Signatory s) {
        return s.getName() != null && !s.getName().isBlank() ? s.getName() : s.getEmail();
    }

    // ── Resend invitation ────────────────────────────────────────────────────

    public DocumentResponse resendDocument(String docId,
                                           int tokenValidDays,
                                           UserDetailsImpl principal,
                                           String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        if (doc.getStatus() == ESignDocument.Status.COMPLETED ||
            doc.getStatus() == ESignDocument.Status.CANCELLED ||
            doc.getStatus() == ESignDocument.Status.EXPIRED) {
            throw new IllegalStateException("Cannot resend a " + doc.getStatus() + " document");
        }

        // Re-invite whoever still needs to sign. SEQUENTIAL → only the current (first
        // not-yet-signed) signatory; PARALLEL → all who haven't signed. Each gets a fresh
        // token (revoking their previous one).
        doc.setSentAt(java.time.LocalDateTime.now());
        doc.setTokenExpiresAt(java.time.LocalDateTime.now().plusDays(tokenValidDays));

        List<ESignDocument.Signatory> pending = effectiveSignatories(doc).stream()
                .filter(s -> ESignDocument.SignatoryStatus.awaiting(s.getStatus()))   // not signed, not removed
                .toList();
        boolean first = true;
        List<java.util.function.Supplier<Boolean>> sends = new ArrayList<>();
        List<ESignDocument.Signatory> issued = new ArrayList<>();
        for (ESignDocument.Signatory s : pending) {
            String token = tokenService.issueSigningToken(doc, s, tokenValidDays);
            issued.add(s);
            if (s.getInvitedAt() == null) s.setInvitedAt(LocalDateTime.now());
            final ESignDocument sendDoc = doc;
            final boolean includeCc = first;
            sends.add(() -> emailService.sendSigningInvitation(sendDoc, s.getName(), s.getEmail(), includeCc, token));
            first = false;
            if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) break; // only the active one
        }
        sendFanOut.runAll(sends);   // provider calls concurrently; mutations above stay on this thread
        // Targeted writes (a whole-document save could undo a signature landing meanwhile).
        docUpdates.set(docId, Map.of("sentAt", doc.getSentAt(), "tokenExpiresAt", doc.getTokenExpiresAt()));
        for (ESignDocument.Signatory s : issued) docUpdates.setSignatoryToken(docId, s);
        doc = reload(docId);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("clientEmail", doc.getClientEmail(), "action", "RESEND",
                       "tokenValidDays", tokenValidDays));

        // Unified audit log entry (resend = SENT action)
        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.SENT, AuditLog.ResourceType.E_SIGN,
                0, Map.of("clientEmail", doc.getClientEmail(), "action", "RESEND"),
                principal.getUsername(), principal.getOrgId());

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    /**
     * Reactivates an EXPIRED document. The creator can revive a document that lapsed because it
     * wasn't signed within its validity window: a fresh signing token + expiry window are issued,
     * everyone who still needs to sign is re-invited, and the document returns to an active status.
     * Signatures captured before expiry are preserved (→ PARTIALLY_SIGNED); otherwise → PENDING.
     */
    public DocumentResponse reactivateDocument(String docId,
                                               int tokenValidDays,
                                               UserDetailsImpl principal,
                                               String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        if (doc.getStatus() != ESignDocument.Status.EXPIRED) {
            throw new IllegalStateException(
                    "Only expired documents can be reactivated (current status: " + doc.getStatus()
                    + "). Use resend for documents that are still active.");
        }

        // Fresh validity window.
        doc.setSentAt(java.time.LocalDateTime.now());
        doc.setTokenExpiresAt(java.time.LocalDateTime.now().plusDays(tokenValidDays));

        // Keep any pre-expiry signatures: some signed → PARTIALLY_SIGNED, otherwise back to PENDING.
        boolean anySigned = effectiveSignatories(doc).stream()
                .anyMatch(s -> s.getStatus() == ESignDocument.SignatoryStatus.SIGNED);
        doc.setStatus(anySigned ? ESignDocument.Status.PARTIALLY_SIGNED : ESignDocument.Status.PENDING);

        // Re-invite whoever still needs to sign (SEQUENTIAL → the current one only; PARALLEL → all).
        List<ESignDocument.Signatory> pending = effectiveSignatories(doc).stream()
                .filter(s -> ESignDocument.SignatoryStatus.awaiting(s.getStatus()))   // not signed, not removed
                .toList();
        boolean first = true;
        List<java.util.function.Supplier<Boolean>> sends = new ArrayList<>();
        for (ESignDocument.Signatory s : pending) {
            String token = tokenService.issueSigningToken(doc, s, tokenValidDays);
            if (s.getInvitedAt() == null) s.setInvitedAt(LocalDateTime.now());
            final ESignDocument sendDoc = doc;
            final boolean includeCc = first;
            sends.add(() -> emailService.sendSigningInvitation(sendDoc, s.getName(), s.getEmail(), includeCc, token));
            first = false;
            if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) break; // only the active one
        }
        sendFanOut.runAll(sends);   // provider calls concurrently; mutations above stay on this thread
        doc = docRepo.save(doc);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("clientEmail", doc.getClientEmail(), "action", "REACTIVATE",
                       "tokenValidDays", tokenValidDays));

        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.SENT, AuditLog.ResourceType.E_SIGN,
                0, Map.of("clientEmail", doc.getClientEmail(), "action", "REACTIVATE"),
                principal.getUsername(), principal.getOrgId());

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    /**
     * Resends the signing invitation to a single signatory (fresh token, revoking their previous one).
     * In SEQUENTIAL mode only the current (first not-yet-signed) signatory can be re-invited.
     */
    public DocumentResponse resendToSignatory(String docId,
                                              String signatoryId,
                                              int tokenValidDays,
                                              UserDetailsImpl principal,
                                              String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        if (doc.getStatus() == ESignDocument.Status.COMPLETED ||
            doc.getStatus() == ESignDocument.Status.CANCELLED ||
            doc.getStatus() == ESignDocument.Status.EXPIRED) {
            throw new IllegalStateException("Cannot resend a " + doc.getStatus() + " document");
        }

        List<ESignDocument.Signatory> sigs = doc.getSignatories();
        if (sigs == null || sigs.isEmpty())
            throw new IllegalArgumentException("This document has no signatories to resend to");

        ESignDocument.Signatory target = sigs.stream()
                .filter(s -> signatoryId.equals(s.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Signatory not found: " + signatoryId));

        if (target.getStatus() == ESignDocument.SignatoryStatus.REMOVED)
            throw new IllegalStateException("This signer was removed from the document — restore them to send a new link.");
        if (target.getStatus() == ESignDocument.SignatoryStatus.SIGNED)
            throw new IllegalStateException("This signatory has already signed the document");

        // In sequential order, only the current signatory holds an active turn.
        if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) {
            ESignDocument.Signatory current = sigs.stream()
                    .sorted(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder))
                    .filter(s -> ESignDocument.SignatoryStatus.awaiting(s.getStatus()))   // not signed, not removed
                    .findFirst().orElse(null);
            if (current == null || !current.getId().equals(target.getId()))
                throw new IllegalStateException(
                        "This document signs in order — you can only resend to the current signatory"
                        + (current != null ? " (" + current.getEmail() + ")" : "") + ".");
        }

        doc.setSentAt(java.time.LocalDateTime.now());
        doc.setTokenExpiresAt(java.time.LocalDateTime.now().plusDays(tokenValidDays));

        String token = tokenService.issueSigningToken(doc, target, tokenValidDays);
        if (target.getInvitedAt() == null) target.setInvitedAt(LocalDateTime.now());
        boolean ok = emailService.sendSigningInvitation(doc, target.getName(), target.getEmail(), false, token);
        docUpdates.set(docId, Map.of("sentAt", doc.getSentAt(), "tokenExpiresAt", doc.getTokenExpiresAt()));
        docUpdates.setSignatoryToken(docId, target);
        doc = reload(docId);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("signatory", target.getEmail(), "action", "RESEND_SIGNATORY",
                       "tokenValidDays", tokenValidDays));

        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.SENT, AuditLog.ResourceType.E_SIGN,
                0, Map.of("signatory", target.getEmail(), "action", "RESEND_SIGNATORY"),
                principal.getUsername(), principal.getOrgId());

        if (!ok) {
            throw new IllegalStateException(
                    "Could not email the invitation to " + target.getEmail()
                    + ". Verify your email sending domain/provider and try again.");
        }

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    // ── Reminders ─────────────────────────────────────────────────────────────

    /** Documents whose signing window is still open (a reminder can meaningfully be sent). */
    static final List<ESignDocument.Status> REMINDABLE_STATUSES = List.of(
            ESignDocument.Status.PENDING,
            ESignDocument.Status.IN_REVIEW,
            ESignDocument.Status.PARTIALLY_SIGNED);

    /**
     * Turns automatic reminders on/off for a single document. Manual "send reminder now"
     * still works when this is off — it only governs the scheduler.
     */
    public DocumentResponse setRemindersEnabled(String docId, boolean enabled,
                                                UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        doc.setRemindersEnabled(enabled);
        docUpdates.set(docId, Map.of("remindersEnabled", enabled));

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("action", enabled ? "AUTO_REMINDERS_ENABLED" : "AUTO_REMINDERS_DISABLED"));

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    /**
     * Manually sends a reminder to every signatory who still needs to sign, right now.
     * Ignores the automatic schedule and the per-document opt-out (a human explicitly asked),
     * but refuses once the document is completed/cancelled or its signing window has closed.
     *
     * @return the updated document (per-signatory {@code reminderCount}/{@code lastReminderAt} advanced)
     */
    public DocumentResponse sendRemindersNow(String docId, UserDetailsImpl principal,
                                             String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);

        if (!REMINDABLE_STATUSES.contains(doc.getStatus()))
            throw new IllegalStateException(
                    "Reminders can only be sent for documents still awaiting signatures (this one is "
                    + doc.getStatus() + ").");
        if (doc.getTokenExpiresAt() != null && doc.getTokenExpiresAt().isBefore(LocalDateTime.now()))
            throw new IllegalStateException(
                    "This document's signing window has expired — reactivate it before reminding.");

        List<ESignDocument.Signatory> pending = pendingSignatories(doc);
        if (pending.isEmpty())
            throw new IllegalStateException("Everyone has already signed — there is no one to remind.");

        // Honor per-signer unsubscribe even for manual sends.
        List<ESignDocument.Signatory> recipients = pending.stream()
                .filter(s -> !s.isRemindersOptedOut())
                .toList();
        if (recipients.isEmpty())
            throw new IllegalStateException(
                    "Everyone still to sign has unsubscribed from reminders for this document.");

        Map<String, Integer> countsBefore = reminderCounts(recipients);
        Map<String, String> tokensBefore = tokenJtis(recipients);
        int sent = dispatchReminders(doc, recipients);
        persistReminders(docId, recipients, countsBefore, tokensBefore);
        doc = reload(docId);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_SENT, ip, ua,
                Map.of("action", "REMINDER_SENT", "trigger", "MANUAL", "recipients", sent));
        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.SENT, AuditLog.ResourceType.E_SIGN,
                0, Map.of("action", "REMINDER_SENT", "trigger", "MANUAL", "recipients", sent),
                principal.getUsername(), principal.getOrgId());

        if (sent == 0)
            throw new IllegalStateException(
                    "Could not email any reminders. Verify your email sending domain/provider and try again.");

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    /**
     * Scheduler entry point: walks all still-open documents with automatic reminders enabled and
     * emails a reminder to each signatory whose next-reminder time (per the org policy) has arrived.
     * Idempotent per tick — timing/cap are re-derived from persisted counters, so a missed tick
     * simply resumes on the next one.
     *
     * @return the number of reminder emails actually sent this sweep
     */
    public int runAutomaticReminderSweep() {
        LocalDateTime now = LocalDateTime.now();
        // Same filter as docRepo.findByStatusInAndTokenExpiresAtAfter, minus the legacy PDF/attachment
        // bytes (never read here). These projected docs are NEVER save()d — a save would wipe the
        // excluded fields — only their signatories are written back with a targeted $set below.
        Query candidatesQuery = Query.query(Criteria.where("status").in(REMINDABLE_STATUSES)
                .and("tokenExpiresAt").gt(now));
        candidatesQuery.fields().exclude("sourcePdfData").exclude("signedPdfData").exclude("clientAttachments");
        List<ESignDocument> candidates = mongoTemplate.find(candidatesQuery, ESignDocument.class);

        int totalSent = 0;
        for (ESignDocument doc : candidates) {
            if (!doc.isRemindersEnabled()) continue;
            if (!orgAccess.orgUsable(doc.getOrgId())) continue;   // org deactivated / deleted

            EsignReminderPolicy policy = resolveReminderPolicy(doc.getOrgId());
            if (!policy.isEnabled()) continue;

            List<ESignDocument.Signatory> due = pendingSignatories(doc).stream()
                    .filter(s -> reminderDue(doc, s, policy, now))
                    .toList();
            boolean touched = !due.isEmpty();
            if (touched) {
                Map<String, Integer> countsBefore = reminderCounts(due);
                Map<String, String> tokensBefore = tokenJtis(due);
                totalSent += dispatchReminders(doc, due);
                // Per-signatory targeted writes. Writing back the whole signatories array (as
                // before) could undo a signature submitted while the reminders were going out.
                persistReminders(doc.getId(), due, countsBefore, tokensBefore);
                auditService.log(doc.getId(), "system",
                        ESignAuditEvent.ActorType.SYSTEM,
                        ESignAuditEvent.EventType.DOCUMENT_SENT, null, null,
                        Map.of("action", "REMINDER_SENT", "trigger", "AUTOMATIC"));
            }
        }
        if (totalSent > 0) log.info("Automatic e-sign reminder sweep sent {} email(s)", totalSent);
        return totalSent;
    }

    private ESignDocument reload(String docId) {
        return docRepo.findById(docId).orElseThrow(() -> new RuntimeException("Document not found: " + docId));
    }

    private static Map<String, Integer> reminderCounts(List<ESignDocument.Signatory> sigs) {
        Map<String, Integer> m = new java.util.HashMap<>();
        for (ESignDocument.Signatory x : sigs) m.put(x.getId(), x.getReminderCount());
        return m;
    }

    private static Map<String, String> tokenJtis(List<ESignDocument.Signatory> sigs) {
        Map<String, String> m = new java.util.HashMap<>();
        for (ESignDocument.Signatory x : sigs) m.put(x.getId(), x.getTokenJti());
        return m;
    }

    /** Saves what a reminder run changed on each signatory: the reminder (if sent) and a re-issued token. */
    private void persistReminders(String docId, List<ESignDocument.Signatory> sigs,
                                  Map<String, Integer> countsBefore, Map<String, String> tokensBefore) {
        for (ESignDocument.Signatory x : sigs) {
            if (x.getId() == null) continue;   // legacy single-signer document
            boolean reminded = x.getReminderCount() > countsBefore.getOrDefault(x.getId(), 0);
            if (reminded) docUpdates.recordReminder(docId, x);
            else if (!java.util.Objects.equals(x.getTokenJti(), tokensBefore.get(x.getId()))) docUpdates.setSignatoryToken(docId, x);
        }
    }

    /** Signatories who have not yet signed (SEQUENTIAL mode limits this to the current turn-holder). */
    private List<ESignDocument.Signatory> pendingSignatories(ESignDocument doc) {
        List<ESignDocument.Signatory> sigs = doc.getSignatories();
        if (sigs == null || sigs.isEmpty()) return List.of();

        List<ESignDocument.Signatory> unsigned = sigs.stream()
                .filter(s -> ESignDocument.SignatoryStatus.awaiting(s.getStatus()))   // not signed, not removed
                .toList();

        if (doc.getSigningMode() == ESignDocument.SigningMode.SEQUENTIAL) {
            return unsigned.stream()
                    .min(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder))
                    .map(List::of).orElse(List.of());
        }
        return unsigned;
    }

    /** Whether {@code s} is due for an automatic reminder now, per the org policy and its history. */
    private boolean reminderDue(ESignDocument doc, ESignDocument.Signatory s,
                                EsignReminderPolicy policy, LocalDateTime now) {
        if (s.isRemindersOptedOut()) return false;   // signer unsubscribed from reminders
        if (s.getReminderCount() >= policy.getMaxReminders()) return false;

        LocalDateTime base;
        int waitHours;
        if (s.getLastReminderAt() != null) {
            base = s.getLastReminderAt();
            waitHours = policy.getRepeatEveryHours();
        } else {
            base = s.getInvitedAt() != null ? s.getInvitedAt() : doc.getSentAt();
            waitHours = policy.getFirstReminderAfterHours();
        }
        if (base == null) return false;   // never actually sent — nothing to remind from
        return !base.plusHours(waitHours).isAfter(now);
    }

    /**
     * Emails one reminder (and texts it when the org's policy turns SMS on and the signatory has a
     * phone) and advances the signatory's counters in memory (caller persists).
     */
    private boolean dispatchReminder(ESignDocument doc, ESignDocument.Signatory s) {
        boolean ok = emailService.sendReminder(doc, s);
        if (s.getPhone() != null && resolveReminderPolicy(doc.getOrgId()).isSmsEnabled()) {
            ok |= smsService.sendReminderSms(doc, s);
        }
        if (ok) {
            s.setLastReminderAt(LocalDateTime.now());
            s.setReminderCount(s.getReminderCount() + 1);
        }
        return ok;
    }

    /**
     * {@link #dispatchReminder} for several signatories of one document: each signatory's
     * email (+ SMS) runs concurrently via {@link ESignSendFanOut} (a task only touches its own
     * signatory's tokenJti), then the counters are advanced here on the caller thread, which
     * also persists the document.
     *
     * @return how many signatories were reached (email or SMS accepted)
     */
    private int dispatchReminders(ESignDocument doc, List<ESignDocument.Signatory> recipients) {
        if (recipients.size() <= 1) {
            return (int) recipients.stream().filter(s -> dispatchReminder(doc, s)).count();
        }
        boolean smsEnabled = recipients.stream().anyMatch(s -> s.getPhone() != null)
                && resolveReminderPolicy(doc.getOrgId()).isSmsEnabled();
        List<java.util.function.Supplier<Boolean>> sends = new ArrayList<>();
        for (ESignDocument.Signatory s : recipients) {
            sends.add(() -> {
                boolean ok = emailService.sendReminder(doc, s);
                if (smsEnabled && s.getPhone() != null) ok |= smsService.sendReminderSms(doc, s);
                return ok;
            });
        }
        List<Boolean> results = sendFanOut.runAll(sends);
        int sent = 0;
        for (int i = 0; i < recipients.size(); i++) {
            if (!Boolean.TRUE.equals(results.get(i))) continue;
            ESignDocument.Signatory s = recipients.get(i);
            s.setLastReminderAt(LocalDateTime.now());
            s.setReminderCount(s.getReminderCount() + 1);
            sent++;
        }
        return sent;
    }

    private EsignReminderPolicy resolveReminderPolicy(String orgId) {
        if (orgId == null) return EsignReminderPolicy.defaults();
        return orgRepo.findById(orgId)
                .map(Organization::effectiveReminderPolicy)
                .orElseGet(EsignReminderPolicy::defaults);
    }

    // ── List / Detail ────────────────────────────────────────────────────────

    public List<DocumentResponse> listMyDocuments(UserDetailsImpl principal) {
        List<ESignDocument> docs = docRepo.findByCreatedByOrderByCreatedAtDesc(principal.getId());
        return docs.stream()
                .map(d -> DocumentResponse.from(d, List.of(), false))
                .toList();
    }

    /**
     * Paginated list of single-sign documents (excludes bulk-batch documents).
     * Scope is determined by the caller's role:
     * <ul>
     *   <li>PLATFORM_ADMIN — all documents across all orgs</li>
     *   <li>ORG_ADMIN      — all documents in their org</li>
     *   <li>ADMIN / USER   — only documents they created</li>
     * </ul>
     *
     * @param status   optional status filter; null means all statuses
     * @param search   optional free-text search across title, client/signatory name &amp; email,
     *                 and exact document id; null/blank means no text filter
     * @param dateFrom optional lower bound (inclusive) on {@code createdAt}
     * @param dateTo   optional upper bound (inclusive) on {@code createdAt}
     * @param page     zero-based page index
     * @param size     page size (max 100)
     */
    public PageResponse<DocumentResponse> listMyDocumentsPaged(
            UserDetailsImpl principal,
            ESignDocument.Status status,
            String search,
            LocalDateTime dateFrom,
            LocalDateTime dateTo,
            int page, int size) {

        Pageable pageable = PageRequest.of(page, Math.min(size, 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        AppUser.Role role = principal.getAppUser().getRole();

        List<Criteria> and = new ArrayList<>();

        // Role scope — mirrors the previous per-role queries.
        switch (role) {
            case PLATFORM_ADMIN -> { /* no scope: all orgs */ }
            case ORG_ADMIN      -> and.add(Criteria.where("orgId").is(principal.getOrgId()));
            default             -> and.add(Criteria.where("createdBy").is(principal.getId()));
        }
        // Single-sign documents only (exclude bulk-batch children), as before.
        and.add(Criteria.where("bulkBatchId").is(null));

        if (status != null)   and.add(Criteria.where("status").is(status));
        if (dateFrom != null || dateTo != null) {
            Criteria created = Criteria.where("createdAt");
            if (dateFrom != null) created = created.gte(dateFrom);
            if (dateTo   != null) created = created.lte(dateTo);
            and.add(created);
        }

        if (search != null && !search.isBlank()) {
            String s  = search.trim();
            String rx = Pattern.quote(s);   // treat the query literally (no regex injection)
            List<Criteria> or = new ArrayList<>(List.of(
                    Criteria.where("title").regex(rx, "i"),
                    Criteria.where("clientName").regex(rx, "i"),
                    Criteria.where("clientEmail").regex(rx, "i"),
                    Criteria.where("signatories.name").regex(rx, "i"),
                    Criteria.where("signatories.email").regex(rx, "i")
            ));
            // Also match an exact document id (24-char hex) so users can paste an ID.
            if (s.matches("^[0-9a-fA-F]{24}$")) or.add(Criteria.where("_id").is(s));
            and.add(new Criteria().orOperator(or.toArray(new Criteria[0])));
        }

        Criteria criteria = new Criteria().andOperator(and.toArray(new Criteria[0]));

        long total = mongoTemplate.count(Query.query(criteria), ESignDocument.class);

        Query q = Query.query(criteria).with(pageable);
        // Never load the heavy embedded byte fields for the list view.
        q.fields().exclude("sourcePdfData").exclude("signedPdfData").exclude("clientAttachments");
        List<ESignDocument> docs = mongoTemplate.find(q, ESignDocument.class);

        Page<ESignDocument> pageResult = new PageImpl<>(docs, pageable, total);

        List<DocumentResponse> content = pageResult.getContent().stream()
                .map(d -> DocumentResponse.from(d, List.of(), false))
                .toList();

        return PageResponse.of(pageResult, content);
    }

    /**
     * Creates an empty batch record (status = PROCESSING) so the frontend can obtain a
     * batch ID before starting its own individual-document loop.
     *
     * @param allowClientUpload when {@code true}, every document created under this batch
     *                          will show the client an optional post-signing file-upload section
     */
    public BulkBatchResponse initBatch(String label, int totalRequested,
                                       boolean allowClientUpload,
                                       List<String> allowedClientUploadFileTypes,
                                       UserDetailsImpl principal) {
        String resolvedLabel = (label != null && !label.isBlank())
                ? label
                : "Bulk Send – " + LocalDateTime.now().toString().substring(0, 16).replace('T', ' ');

        ESignBulkBatch batch = batchRepo.save(ESignBulkBatch.builder()
                .createdBy(principal.getId())
                .orgId(principal.getOrgId())
                .label(resolvedLabel)
                .totalRequested(totalRequested)
                .allowClientUpload(allowClientUpload)
                .allowedClientUploadFileTypes(allowedClientUploadFileTypes != null
                        ? allowedClientUploadFileTypes : List.of())
                .status(ESignBulkBatch.Status.PROCESSING)
                .build());

        return BulkBatchResponse.from(batch);
    }

    /**
     * Updates the batch with final counters after the frontend has finished processing.
     * Ownership is enforced.
     */
    public BulkBatchResponse finalizeBatch(String batchId, int totalCreated, int totalSent, int totalFailed,
                                           UserDetailsImpl principal) {
        // Reuse the role-aware getBatch() which already enforces access rules
        getBatch(batchId, principal); // throws AccessDeniedException if not allowed

        ESignBulkBatch batch = batchRepo.findById(batchId)
                .orElseThrow(() -> new IllegalArgumentException("Batch not found: " + batchId));

        ESignBulkBatch.Status status = totalFailed == 0     ? ESignBulkBatch.Status.COMPLETED
                                     : totalCreated == 0    ? ESignBulkBatch.Status.FAILED
                                     : ESignBulkBatch.Status.PARTIAL;

        batch.setTotalCreated(totalCreated);
        batch.setTotalSent(totalSent);
        batch.setTotalFailed(totalFailed);
        batch.setStatus(status);
        return BulkBatchResponse.from(batchRepo.save(batch));
    }

    /**
     * Paginated list of bulk batches, scoped by the caller's role:
     * <ul>
     *   <li>PLATFORM_ADMIN — all batches</li>
     *   <li>ORG_ADMIN      — all batches in their org</li>
     *   <li>ADMIN / USER   — only their own batches</li>
     * </ul>
     */
    public PageResponse<BulkBatchResponse> listMyBatches(UserDetailsImpl principal, int page, int size) {
        Pageable pageable = PageRequest.of(page, Math.min(size, 100));
        AppUser.Role role = principal.getAppUser().getRole();

        Page<ESignBulkBatch> pageResult = switch (role) {
            case PLATFORM_ADMIN ->
                    batchRepo.findAllByOrderByCreatedAtDesc(pageable);
            case ORG_ADMIN ->
                    batchRepo.findByOrgIdOrderByCreatedAtDesc(principal.getOrgId(), pageable);
            default ->
                    batchRepo.findByCreatedByOrderByCreatedAtDesc(principal.getId(), pageable);
        };

        List<BulkBatchResponse> content = pageResult.getContent().stream()
                .map(BulkBatchResponse::from)
                .toList();

        return PageResponse.of(pageResult, content);
    }

    /**
     * Returns summary for a single batch.
     * PLATFORM_ADMIN sees any batch; ORG_ADMIN sees batches in their org;
     * others are restricted to their own.
     */
    public BulkBatchResponse getBatch(String batchId, UserDetailsImpl principal) {
        ESignBulkBatch batch = batchRepo.findById(batchId)
                .orElseThrow(() -> new IllegalArgumentException("Batch not found: " + batchId));

        AppUser.Role role = principal.getAppUser().getRole();
        if (role == AppUser.Role.PLATFORM_ADMIN) {
            return BulkBatchResponse.from(batch);
        }
        if (role == AppUser.Role.ORG_ADMIN) {
            if (!principal.getOrgId().equals(batch.getOrgId()))
                throw new AccessDeniedException("Access denied to batch: " + batchId);
            return BulkBatchResponse.from(batch);
        }
        if (!batch.getCreatedBy().equals(principal.getId()))
            throw new AccessDeniedException("Access denied to batch: " + batchId);
        return BulkBatchResponse.from(batch);
    }

    /**
     * Paginated list of documents belonging to a specific batch.
     * Access is verified via {@link #getBatch(String, UserDetailsImpl)} before listing.
     */
    public PageResponse<DocumentResponse> listBatchDocuments(
            String batchId, UserDetailsImpl principal, int page, int size) {

        // Verify access to the batch first (enforces role-based rules)
        getBatch(batchId, principal);

        // Same as docRepo.findByBulkBatchIdOrderByCreatedAtDesc, but without the legacy embedded
        // PDF/attachment bytes (as in listMyDocumentsPaged). Mapped to responses only, never saved.
        Pageable pageable = PageRequest.of(page, Math.min(size, 100),
                Sort.by(Sort.Direction.DESC, "createdAt"));
        Criteria batchCriteria = Criteria.where("bulkBatchId").is(batchId);
        long total = mongoTemplate.count(Query.query(batchCriteria), ESignDocument.class);
        Query q = Query.query(batchCriteria).with(pageable);
        q.fields().exclude("sourcePdfData").exclude("signedPdfData").exclude("clientAttachments");
        Page<ESignDocument> pageResult =
                new PageImpl<>(mongoTemplate.find(q, ESignDocument.class), pageable, total);

        List<DocumentResponse> content = pageResult.getContent().stream()
                .map(d -> DocumentResponse.from(d, List.of(), false))
                .toList();

        return PageResponse.of(pageResult, content);
    }

    public DocumentResponse getDocument(String docId, UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        boolean pdfAccess = canViewPdf(doc, principal);
        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        // Include PDF bytes/URLs ONLY for flow participants; others still get metadata
        // (Overview, Audit Trail) but no document content.
        DocumentResponse resp = DocumentResponse.from(doc, fields, pdfAccess);
        // Phone numbers are for the sender's eyes only (SMS reminders) — added here, not in from().
        if (doc.getSignatories() != null && resp.getSignatories() != null) {
            Map<String, String> phones = new java.util.HashMap<>();
            doc.getSignatories().forEach(s -> { if (s.getPhone() != null) phones.put(s.getId(), s.getPhone()); });
            resp.getSignatories().forEach(s -> s.setPhone(phones.get(s.getId())));
        }
        if (pdfAccess) {
            resp.setSourcePdfUrl(esignStorage.sourcePresignedUrl(doc));
            resp.setSignedPdfUrl(esignStorage.signedPresignedUrl(doc));
        }
        resp.setCanViewPdf(pdfAccess);
        return resp;
    }

    /**
     * Re-sends the final signed PDF (and the CC "signed" notice) to all completion recipients,
     * refreshing the per-recipient notification record. Only valid once the document is COMPLETED.
     */
    public DocumentResponse resendFinalCopy(String docId, UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (doc.getStatus() != ESignDocument.Status.COMPLETED)
            throw new IllegalStateException("The signed copy can only be resent once the document is completed.");

        // Resolve the creator's identity for the email greeting (same as the finalize flow).
        var creatorOpt = userRepo.findById(doc.getCreatedBy());
        String creatorEmail = creatorOpt.map(AppUser::getEmail).orElse(null);
        String creatorName  = creatorOpt
                .map(u -> ((u.getFirstName() != null ? u.getFirstName() : "") + " "
                         + (u.getLastName()  != null ? u.getLastName()  : "")).trim())
                .filter(s -> !s.isBlank())
                .orElse(null);

        byte[] signedBytes = esignStorage.resolveSignedBytes(doc);
        if (signedBytes == null || signedBytes.length == 0)
            throw new IllegalStateException("The signed PDF is not available to resend.");

        var notifications = emailService.sendCompletionEmails(doc, creatorEmail, creatorName, signedBytes);
        doc.setCompletionNotifications(notifications);
        docRepo.save(doc);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.COMPLETION_EMAIL_SENT, ip, ua,
                Map.of("resend", true, "recipients", notifications.size()));

        return getDocument(docId, principal);
    }

    /** Role + display name of a completion recipient, derived from the document. */
    private record RecipientInfo(ESignDocument.NotificationRole role, String name) {}

    /**
     * Re-sends the final signed copy (or CC notice) to a SINGLE recipient and refreshes just that
     * recipient's notification record. The email must belong to the document (signatory, creator,
     * copy recipient, or invitation-CC); otherwise the request is rejected.
     */
    public DocumentResponse resendFinalCopyToRecipient(String docId, String email,
                                                       UserDetailsImpl principal, String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (doc.getStatus() != ESignDocument.Status.COMPLETED)
            throw new IllegalStateException("The signed copy can only be resent once the document is completed.");

        String target = email == null ? "" : email.trim();
        if (target.isBlank())
            throw new IllegalArgumentException("A recipient email is required.");

        RecipientInfo info = resolveRecipient(doc, target);
        if (info == null)
            throw new IllegalArgumentException("That email is not a recipient of this document.");

        byte[] signedBytes = esignStorage.resolveSignedBytes(doc);
        if (signedBytes == null || signedBytes.length == 0)
            throw new IllegalStateException("The signed PDF is not available to resend.");

        ESignDocument.CompletionNotification updated =
                emailService.sendCompletionToRecipient(doc, target, info.name(), info.role(), signedBytes);

        // Replace this recipient's record (keep everyone else's), then persist.
        List<ESignDocument.CompletionNotification> list = doc.getCompletionNotifications() != null
                ? new ArrayList<>(doc.getCompletionNotifications()) : new ArrayList<>();
        list.removeIf(n -> n.getEmail() != null && n.getEmail().equalsIgnoreCase(target));
        list.add(updated);
        doc.setCompletionNotifications(list);
        docRepo.save(doc);

        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.COMPLETION_EMAIL_SENT, ip, ua,
                Map.of("resend", true, "recipient", target));

        return getDocument(docId, principal);
    }

    /**
     * Classifies an email against the document's recipients, following the same precedence the
     * completion send uses (signatory &gt; creator &gt; copy recipient &gt; invitation-CC), so an
     * individual resend reproduces how the person was originally notified. Returns null if the
     * email is not a recipient.
     */
    private RecipientInfo resolveRecipient(ESignDocument doc, String email) {
        if (doc.getSignatories() != null && !doc.getSignatories().isEmpty()) {
            for (ESignDocument.Signatory s : doc.getSignatories())
                if (s.getEmail() != null && s.getEmail().trim().equalsIgnoreCase(email))
                    return new RecipientInfo(ESignDocument.NotificationRole.SIGNATORY, s.getName());
        } else if (doc.getClientEmail() != null && doc.getClientEmail().trim().equalsIgnoreCase(email)) {
            return new RecipientInfo(ESignDocument.NotificationRole.SIGNATORY, doc.getClientName());
        }

        AppUser creator = doc.getCreatedBy() != null ? userRepo.findById(doc.getCreatedBy()).orElse(null) : null;
        if (creator != null && creator.getEmail() != null && creator.getEmail().trim().equalsIgnoreCase(email)) {
            String name = ((creator.getFirstName() != null ? creator.getFirstName() : "") + " "
                         + (creator.getLastName()  != null ? creator.getLastName()  : "")).trim();
            return new RecipientInfo(ESignDocument.NotificationRole.CREATOR, name.isBlank() ? null : name);
        }

        if (containsIgnoreCase(doc.getCompletionCcEmails(), email))
            return new RecipientInfo(ESignDocument.NotificationRole.COMPLETION_CC, null);
        if (containsIgnoreCase(doc.getCcEmails(), email))
            return new RecipientInfo(ESignDocument.NotificationRole.INVITATION_CC, null);
        return null;
    }

    private boolean containsIgnoreCase(List<String> list, String email) {
        return list != null && list.stream().anyMatch(x -> x != null && x.trim().equalsIgnoreCase(email));
    }

    /**
     * PDF access is limited to the people in the signing flow: the creator (initiator)
     * and the signatories (matched by email, incl. the legacy single-signer). Everyone
     * else — including org/platform admins who can still see the document's metadata —
     * is denied the source/signed PDF.
     */
    private boolean canViewPdf(ESignDocument doc, UserDetailsImpl principal) {
        if (doc.getCreatedBy() != null && doc.getCreatedBy().equals(principal.getId())) return true;
        String email = principal.getUsername();
        if (email == null || email.isBlank()) return false;
        if (doc.getSignatories() != null && doc.getSignatories().stream()
                .anyMatch(s -> s.getEmail() != null && email.equalsIgnoreCase(s.getEmail())))
            return true;
        return email.equalsIgnoreCase(doc.getClientEmail());   // legacy single-signer
    }

    /** Signed PDF bytes for download (cloud or legacy); null if not yet generated. */
    public byte[] getSignedPdfBytes(String docId, UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (!canViewPdf(doc, principal))
            throw new AccessDeniedException("You don't have access to view this document.");
        return esignStorage.resolveSignedBytes(doc);
    }

    /**
     * Source (unsigned) PDF bytes for the creator's editor — served same-origin so the
     * field-placement editor can render cloud-stored PDFs without needing bucket CORS.
     * Cloud or legacy embedded; null if not available.
     */
    public byte[] getSourcePdfBytes(String docId, UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (!canViewPdf(doc, principal))
            throw new AccessDeniedException("You don't have access to view this document.");
        return esignStorage.resolveSourceBytes(doc);
    }

    // ── Revoke view-only links ──────────────────────────────────────────────

    /**
     * Invalidates every view-only (CC) link issued so far. Signing links are untouched;
     * recipients can still open the document from their signer inbox (which mints a fresh link).
     */
    public DocumentResponse revokeViewLinks(String docId, UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        doc.setViewLinksRevokedAt(LocalDateTime.now());
        docRepo.save(doc);
        log.info("View links revoked for e-sign document '{}' by '{}'", docId, principal.getUsername());
        return getDocument(docId, principal);
    }

    // ── Cancel ──────────────────────────────────────────────────────────────

    public DocumentResponse cancelDocument(String docId, UserDetailsImpl principal,
                                           String ip, String ua) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        // Signed / completed documents are final; a second cancel would re-fire the webhook event.
        if (doc.getStatus() == ESignDocument.Status.SIGNED || doc.getStatus() == ESignDocument.Status.COMPLETED
                || doc.getStatus() == ESignDocument.Status.CANCELLED) {
            throw new IllegalStateException("This document can't be cancelled (status: " + doc.getStatus() + ").");
        }
        doc.setStatus(ESignDocument.Status.CANCELLED);
        doc.setViewLinksRevokedAt(LocalDateTime.now());
        docRepo.save(doc);
        esignEvents.cancelled(doc);
        // Kill outstanding signing links so the cancelled document can no longer be signed.
        tokenService.revokeAllForDocument(docId);
        auditService.log(docId, principal.getUsername(),
                ESignAuditEvent.ActorType.CREATOR,
                ESignAuditEvent.EventType.DOCUMENT_CANCELLED, ip, ua, null);

        // Unified audit log entry
        auditLogService.log(
                doc.getId(), doc.getTitle(),
                AuditLog.Action.CANCELLED, AuditLog.ResourceType.E_SIGN,
                0, null,
                principal.getUsername(), principal.getOrgId());

        List<ESignSignatureField> fields = fieldRepo.findByDocumentIdOrderByPageAscYAsc(docId);
        return DocumentResponse.from(doc, fields, false);
    }

    // ── Audit trail ──────────────────────────────────────────────────────────

    public List<ESignAuditEvent> getAuditTrail(String docId, UserDetailsImpl principal) {
        getAccessibleDoc(docId, principal); // access check
        return auditService.getAuditTrail(docId);
    }

    // ── Client attachments (creator access) ──────────────────────────────────

    /**
     * Returns attachment metadata (no file bytes) for the creator's document detail view.
     */
    public List<java.util.Map<String, Object>> listAttachments(String docId, UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        if (doc.getClientAttachments() == null || doc.getClientAttachments().isEmpty())
            return java.util.List.of();
        return doc.getClientAttachments().stream()
                .map(a -> java.util.Map.<String, Object>of(
                        "id",          a.getId(),
                        "fileName",    a.getFileName()    != null ? a.getFileName()    : "",
                        "contentType", a.getContentType() != null ? a.getContentType() : "",
                        "fileSize",    a.getFileSize(),
                        "uploadedAt",  a.getUploadedAt()  != null ? a.getUploadedAt().toString() : ""
                ))
                .toList();
    }

    /**
     * Returns the full attachment (including bytes) so the creator can download it.
     */
    public ESignDocument.ClientAttachment getAttachment(String docId,
                                                        String attachmentId,
                                                        UserDetailsImpl principal) {
        ESignDocument doc = getAccessibleDoc(docId, principal);
        return doc.getClientAttachments().stream()
                .filter(a -> attachmentId.equals(a.getId()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Attachment not found: " + attachmentId));
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /**
     * Role-aware document access check.
     * <ul>
     *   <li>PLATFORM_ADMIN — any document</li>
     *   <li>ORG_ADMIN      — any document in their org</li>
     *   <li>ADMIN / USER   — only documents they created</li>
     * </ul>
     */
    private ESignDocument getAccessibleDoc(String docId, UserDetailsImpl principal) {
        ESignDocument doc = docRepo.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + docId));

        AppUser.Role role = principal.getAppUser().getRole();

        if (role == AppUser.Role.PLATFORM_ADMIN) {
            return doc; // platform admin sees everything
        }
        if (role == AppUser.Role.ORG_ADMIN) {
            if (!principal.getOrgId().equals(doc.getOrgId()))
                throw new AccessDeniedException("Access denied to document: " + docId);
            return doc;
        }
        // ADMIN / USER — strict ownership
        if (!doc.getCreatedBy().equals(principal.getId()))
            throw new AccessDeniedException("Access denied to document: " + docId);
        return doc;
    }

    /**
     * Strict ownership check — kept for the internal bulk-create send flow
     * where the creator is the expected owner and no elevated-role bypass is needed.
     */
    private ESignDocument getOwnedDoc(String docId, String userId) {
        ESignDocument doc = docRepo.findById(docId)
                .orElseThrow(() -> new IllegalArgumentException("Document not found: " + docId));
        if (!doc.getCreatedBy().equals(userId))
            throw new AccessDeniedException("Access denied to document: " + docId);
        return doc;
    }

    private ESignDocument.SigningMode parseSigningMode(String raw) {
        if (raw == null || raw.isBlank()) return ESignDocument.SigningMode.PARALLEL;
        try { return ESignDocument.SigningMode.valueOf(raw.trim().toUpperCase()); }
        catch (IllegalArgumentException e) { return ESignDocument.SigningMode.PARALLEL; }
    }

    /**
     * Builds the ordered signatory list for a new document. Multi-party requests use
     * {@code req.signatories}; otherwise a single signatory is derived from the client fields
     * (covers the legacy single-sign flow and bulk send). Always returns at least one entry.
     */
    private List<ESignDocument.Signatory> buildSignatories(CreateDocumentRequest req) {
        List<ESignDocument.Signatory> result = new ArrayList<>();
        if (req.getSignatories() != null && !req.getSignatories().isEmpty()) {
            int i = 0;
            for (CreateDocumentRequest.SignatoryRequest s : req.getSignatories()) {
                i++;
                if (s.getEmail() == null || s.getEmail().isBlank()
                        || s.getName() == null || s.getName().isBlank())
                    throw new IllegalArgumentException("Each signatory needs a name and an email");
                result.add(ESignDocument.Signatory.builder()
                        .id(java.util.UUID.randomUUID().toString())
                        .name(s.getName().trim())
                        .email(s.getEmail().trim())
                        .phone(ESignSmsService.normalizePhone(s.getPhone()))
                        .signingOrder(s.getSigningOrder() != null ? s.getSigningOrder() : i)
                        .status(ESignDocument.SignatoryStatus.PENDING)
                        .build());
            }
            // Normalise to a contiguous 1..n order
            result.sort(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder));
            for (int k = 0; k < result.size(); k++) result.get(k).setSigningOrder(k + 1);
        } else {
            if (req.getClientEmail() == null || req.getClientEmail().isBlank()
                    || req.getClientName() == null || req.getClientName().isBlank())
                throw new IllegalArgumentException(
                        "clientName and clientEmail are required when no signatories are provided");
            result.add(ESignDocument.Signatory.builder()
                    .id(java.util.UUID.randomUUID().toString())
                    .name(req.getClientName().trim())
                    .email(req.getClientEmail().trim())
                    .signingOrder(1)
                    .status(ESignDocument.SignatoryStatus.PENDING)
                    .build());
        }
        return result;
    }

    /**
     * Returns the document's signatories, ordered. For legacy documents created before the
     * multi-signatory feature (empty list) a single synthetic signatory is derived from the
     * client fields so the send/sign flow can treat every document uniformly.
     */
    private List<ESignDocument.Signatory> effectiveSignatories(ESignDocument doc) {
        if (doc.getSignatories() != null && !doc.getSignatories().isEmpty()) {
            return doc.getSignatories().stream()
                    .sorted(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder))
                    .toList();
        }
        return List.of(ESignDocument.Signatory.builder()
                .id(null)   // legacy: tokens carry a null signatoryId
                .name(doc.getClientName())
                .email(doc.getClientEmail())
                .signingOrder(1)
                .status(ESignDocument.SignatoryStatus.PENDING)
                .build());
    }

    private byte[] decodeBase64Pdf(String base64) {
        String data = base64.contains(",") ? base64.substring(base64.indexOf(',') + 1) : base64;
        return Base64.getDecoder().decode(data.trim());
    }

    /** PDF header ("%PDF-") within the first 1024 bytes — what PDF readers accept. */
    private static boolean isPdf(byte[] b) {
        if (b == null) return false;
        for (int i = 0, end = Math.min(b.length - 5, 1024); i <= end; i++)
            if (b[i] == '%' && b[i + 1] == 'P' && b[i + 2] == 'D' && b[i + 3] == 'F' && b[i + 4] == '-') return true;
        return false;
    }

    private String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(data));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
