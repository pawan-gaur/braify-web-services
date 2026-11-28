package com.braify.feature.esign.service;

import com.braify.feature.branding.service.OrgBrandingService;
import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignSignatureField;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.interactive.action.PDActionURI;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAnnotationLink;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDBorderStyleDictionary;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

@Slf4j
@Service
@RequiredArgsConstructor
public class ESignPdfService {

    private final OrganizationRepository orgRepository;
    private final OrgBrandingService     brandingService;

    /** Public base URL of the app; used to build the /verify/{id} link printed on the audit report. */
    @Value("${app.base-url:https://braify.com}")
    private String baseUrl;

    // ── Public API ──────────────────────────────────────────────────────────

    /**
     * Stamps all signed field values onto the source PDF.
     * Returns the stamped PDF bytes.
     */
    public byte[] stampSignatures(ESignDocument doc,
                                  byte[] sourcePdf,
                                  List<ESignSignatureField> fields,
                                  String creatorName,
                                  String creatorEmail) throws IOException {
        try (PDDocument pdf = PDDocument.load(new ByteArrayInputStream(sourcePdf))) {
            FONTS.set(new Fonts(pdf));
            // Some uploaded PDFs (e.g. bank / institution forms) carry a permissions / owner-password
            // encryption dictionary. They open fine (empty user password) and render in the browser,
            // but PDFBox refuses to SAVE a modified copy while an encryption dictionary is present
            // ("PDF contains an encryption dictionary…"). Strip the encryption so the stamped signed
            // copy can be written. The signed output gets its own SHA-256 + tamper-evident audit trail.
            if (pdf.isEncrypted()) {
                pdf.setAllSecurityToBeRemoved(true);
                log.info("Removed encryption dictionary from source PDF before stamping (doc {})", doc.getId());
            }

            int totalPages = pdf.getNumberOfPages();

            // Resolve each field's signer name from the document's signatories (fallback: client name).
            java.util.Map<String, String> signatoryNames = new java.util.HashMap<>();
            if (doc.getSignatories() != null)
                doc.getSignatories().forEach(s -> signatoryNames.put(s.getId(), s.getName()));

            for (ESignSignatureField field : fields) {
                if (field.getValue() == null || field.getValue().isBlank()) continue;

                // Creator pre-filled/signed fields are attributed to the sender, not a signatory.
                String signerName;
                if (field.getFilledBy() == ESignSignatureField.FilledBy.CREATOR) {
                    signerName = creatorName;
                } else if (field.getSignatoryId() != null && signatoryNames.containsKey(field.getSignatoryId())) {
                    signerName = signatoryNames.get(field.getSignatoryId());
                } else {
                    signerName = doc.getClientName();
                }

                // page 0 → stamp every page; otherwise stamp 1-based page index
                int startPage = field.getPage() == 0 ? 0 : field.getPage() - 1;
                int endPage   = field.getPage() == 0 ? totalPages - 1 : field.getPage() - 1;

                for (int p = startPage; p <= endPage; p++) {
                    PDPage page = pdf.getPage(p);
                    stampField(pdf, page, field, signerName);
                }
            }

            // Fingerprint the SIGNED CONTENT before the audit report is appended. The report
            // itself cannot carry the hash of the final file (that value would depend on the
            // report bytes, which now include the value — a self-reference), so the
            // "Document Hash (SHA-256)" printed in the History is the digest of the signed
            // document up to this point. The whole-file hash used by /verify is computed
            // separately by the caller and stored as ESignDocument.signedPdfHash.
            ByteArrayOutputStream contentOut = new ByteArrayOutputStream();
            pdf.save(contentOut);
            String signedContentHash = sha256Hex(contentOut.toByteArray());

            // Append the Final Audit Report page(s)
            appendAuditReport(pdf, doc, fields, creatorName, creatorEmail, signedContentHash);

            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pdf.save(out);
            return out.toByteArray();
        } finally {
            FONTS.remove();
        }
    }

    /** SHA-256 hex digest of the supplied bytes. */
    public String sha256Hex(byte[] data) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(data);
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    // ── Private helpers ─────────────────────────────────────────────────────

    private void stampField(PDDocument pdf, PDPage page, ESignSignatureField field, String signerName) throws IOException {
        PDRectangle mediaBox = page.getMediaBox();
        float pageW = mediaBox.getWidth();
        float pageH = mediaBox.getHeight();

        // Convert % → points (PDFBox: origin at bottom-left)
        float x      = (float) (field.getX()      / 100.0 * pageW);
        float width  = (float) (field.getWidth()   / 100.0 * pageW);
        float height = (float) (field.getHeight()  / 100.0 * pageH);
        // top-left % → PDFBox bottom-left
        float y = pageH - (float) (field.getY() / 100.0 * pageH) - height;

        ESignSignatureField.SigningMethod method = field.getSigningMethod();
        ESignSignatureField.FieldType type = field.getFieldType();

        try (PDPageContentStream cs = new PDPageContentStream(
                pdf, page, PDPageContentStream.AppendMode.APPEND, true, true)) {

            if (type == ESignSignatureField.FieldType.CHECKBOX) {
                // Value is "true"/"false"; draw a checkmark only when checked (no caption).
                if (isChecked(field.getValue())) drawCheckmark(cs, x, y, width, height);
                return;
            }

            if (method == ESignSignatureField.SigningMethod.TYPE) {
                // Typed text — Arial (Helvetica is metrically Arial), upright (not italic).
                // Font size is the field's chosen size (points), default 12; vertically centred in the box.
                int fontPt = field.getFontSize() != null && field.getFontSize() > 0 ? field.getFontSize() : 12;
                float baseline = y + (height - fontPt) / 2f + fontPt * 0.16f;   // roughly vertically centred
                // DATE values are stored ISO (yyyy-MM-dd); render them as dd/MM/yyyy.
                String text = type == ESignSignatureField.FieldType.DATE
                        ? formatDateDmy(field.getValue()) : field.getValue();
                cs.beginText();
                PDFont tf = fonts().pick(PDType1Font.HELVETICA, text);
                cs.setFont(tf, fontPt);
                cs.newLineAtOffset(x + 2, Math.max(y + 1, baseline));
                cs.showText(fonts().clean(tf, text));
                cs.endText();

            } else {
                // DRAW / UPLOAD / STAMP — value is a base64 data-URL or pure base64 PNG.
                // Preserve the image's aspect ratio (fit within the box, centred) so uploaded
                // signatures/stamps are never stretched/distorted.
                byte[] imgBytes = decodeBase64Image(field.getValue());
                PDImageXObject img = PDImageXObject.createFromByteArray(pdf, imgBytes, "sig");
                float iw = img.getWidth(), ih = img.getHeight();
                float scale = Math.min(width / iw, height / ih);
                float drawW = iw * scale, drawH = ih * scale;
                float drawX = x + (width  - drawW) / 2f;
                float drawY = y + (height - drawH) / 2f;
                cs.drawImage(img, drawX, drawY, drawW, drawH);
            }

            // Adobe-style caption under signature/initials: an underline + "Name (timestamp)".
            // Stamps are shown as-is (no caption).
            if (type == ESignSignatureField.FieldType.SIGNATURE
                    || type == ESignSignatureField.FieldType.INITIALS) {
                // Render the timestamp in the SIGNER's timezone (with GMT offset), not the server's.
                String ts = ESignTimeFormat.caption(field.getSignedAt(), field.getSignedTimeZone());
                drawSignatureCaption(cs, x, y, width, signerName, ts);
            }
        }
    }

    /** Reformats a stored ISO date value (yyyy-MM-dd) as dd/MM/yyyy; returns other input unchanged. */
    private String formatDateDmy(String v) {
        if (v == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("^(\\d{4})-(\\d{2})-(\\d{2})$").matcher(v.trim());
        return m.matches() ? m.group(3) + "/" + m.group(2) + "/" + m.group(1) : v;
    }

    /** A checkbox is "checked" when its value is a truthy string. */
    private boolean isChecked(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase();
        return v.equals("true") || v.equals("checked") || v.equals("yes") || v.equals("1") || v.equals("x");
    }

    /**
     * Draws a checkmark (two vector strokes) fitted inside the field box. Font-independent, so it
     * never trips PDFBox's WinAnsi glyph limits the way a "✓" character would.
     */
    private void drawCheckmark(PDPageContentStream cs, float x, float y, float w, float h) throws IOException {
        float pad = Math.min(w, h) * 0.15f;
        float bx = x + pad, by = y + pad, bw = w - 2 * pad, bh = h - 2 * pad;
        cs.setStrokingColor(0.10f, 0.10f, 0.10f);
        cs.setLineWidth(Math.max(1.2f, Math.min(bw, bh) * 0.14f));
        cs.setLineCapStyle(1);   // round caps for a cleaner tick
        cs.moveTo(bx + bw * 0.15f, by + bh * 0.48f);
        cs.lineTo(bx + bw * 0.40f, by + bh * 0.18f);
        cs.lineTo(bx + bw * 0.85f, by + bh * 0.82f);
        cs.stroke();
        cs.setStrokingColor(0f, 0f, 0f);
    }

    /**
     * Draws the blue underline + caption below a stamped signature — the signer's name on one line
     * and the full timestamp on the next, each auto-sized down to fit the field width so the
     * timestamp is never cut off.
     */
    private void drawSignatureCaption(PDPageContentStream cs, float x, float y, float width,
                                      String signerName, String ts) throws IOException {
        String name = safe(signerName == null ? "" : signerName);
        String time = safe(ts == null ? "" : ts);
        if (name.isEmpty() && time.isEmpty()) return;

        // Underline just below the signature box
        cs.setStrokingColor(0.16f, 0.38f, 0.90f);
        cs.setLineWidth(0.6f);
        cs.moveTo(x, y - 1);
        cs.lineTo(x + width, y - 1);
        cs.stroke();

        cs.setNonStrokingColor(0.16f, 0.38f, 0.90f);
        float lineY = y - 8;
        if (!name.isEmpty()) lineY = drawCaptionLine(cs, x, lineY, width, name);
        if (!time.isEmpty()) drawCaptionLine(cs, x, lineY, width, time);
        cs.setNonStrokingColor(0f, 0f, 0f);   // reset for any subsequent drawing
    }

    /** Draws one caption line, shrinking the font (7→5pt) to fit the width; returns the next y. */
    private float drawCaptionLine(PDPageContentStream cs, float x, float y, float width, String text) throws IOException {
        float size = 7f;
        while (size > 5f && textWidth(PDType1Font.HELVETICA, size, text) > width) size -= 0.5f;
        String line = ellipsize(PDType1Font.HELVETICA, size, text, width);   // last-resort trim at min size
        PDFont f = fonts().pick(PDType1Font.HELVETICA, line);
        cs.beginText();
        cs.setFont(f, size);
        cs.newLineAtOffset(x, y);
        cs.showText(fonts().clean(f, line));
        cs.endText();
        return y - (size + 1.5f);
    }

    // ── Final Audit Report ───────────────────────────────────────────────────

    /** One line of the audit history (with its colour marker + optional sub-line). */
    private record AuditEvent(LocalDateTime ts, float r, float g, float b, String primary, String sub) {}

    /**
     * Appends an Adobe-style "Final Audit Report": a header, a summary box
     * (Created / By / Status / Transaction ID) and a chronological history of the signing events.
     * Spills onto additional pages when the history is long.
     */
    private void appendAuditReport(PDDocument pdf, ESignDocument doc, List<ESignSignatureField> fields,
                                   String creatorName, String creatorEmail, String signedContentHash) throws IOException {
        final float pageW = PDRectangle.A4.getWidth();
        final float pageH = PDRectangle.A4.getHeight();
        final float margin = 45;
        final float contentW = pageW - 2 * margin;
        final float bottom = 55;

        final PDType1Font bold = PDType1Font.HELVETICA_BOLD;
        final PDType1Font reg  = PDType1Font.HELVETICA;

        PDPage page = new PDPage(PDRectangle.A4);
        pdf.addPage(page);
        PDPageContentStream cs = new PDPageContentStream(pdf, page);
        float y = pageH - margin;

        // Title
        cs.setNonStrokingColor(0.10f, 0.36f, 0.80f);
        y = drawWrapped(cs, bold, 18, margin, y, contentW, nz(doc.getTitle(), "Document"), 22);
        cs.setNonStrokingColor(0f, 0f, 0f);
        y -= 4;

        // "Final Audit Report" + report date
        drawText(cs, reg, 10, margin, y, "Final Audit Report");
        String reportDate = (doc.getCompletedAt() != null ? doc.getCompletedAt() : LocalDateTime.now())
                .toLocalDate().toString();
        drawRightText(cs, reg, 10, pageW - margin, y, reportDate);
        y -= 22;

        // Summary box
        float rowH = 18;
        float boxH = rowH * 4 + 10;
        cs.setStrokingColor(0.80f, 0.80f, 0.80f);
        cs.addRect(margin, y - boxH, contentW, boxH);
        cs.stroke();
        float ry = y - 14;
        float labelX = margin + 12, valX = margin + 120;
        String by = creatorName != null
                ? creatorName + (creatorEmail != null ? " (" + creatorEmail + ")" : "")
                : (creatorEmail != null ? creatorEmail : "-");
        drawKV(cs, reg, bold, labelX, valX, pageW - margin, ry, "Created:", ESignTimeFormat.audit(doc.getCreatedAt())); ry -= rowH;
        drawKV(cs, reg, bold, labelX, valX, pageW - margin, ry, "By:", by); ry -= rowH;
        drawKV(cs, reg, bold, labelX, valX, pageW - margin, ry, "Status:", statusLabel(doc.getStatus())); ry -= rowH;
        drawKV(cs, reg, bold, labelX, valX, pageW - margin, ry, "Transaction ID:", nz(doc.getId(), "-"));
        y -= boxH + 22;

        // History heading
        y = drawWrapped(cs, bold, 14, margin, y, contentW, "\"" + nz(doc.getTitle(), "Document") + "\" History", 18);
        y -= 8;

        // Chronological events
        for (AuditEvent ev : buildAuditEvents(doc, fields, creatorName, creatorEmail, signedContentHash)) {
            if (y - 30 < bottom) {                 // new page when out of room
                cs.close();
                page = new PDPage(PDRectangle.A4);
                pdf.addPage(page);
                cs = new PDPageContentStream(pdf, page);
                y = pageH - margin;
            }
            cs.setNonStrokingColor(ev.r(), ev.g(), ev.b());
            cs.addRect(margin, y - 7, 6, 6);
            cs.fill();
            cs.setNonStrokingColor(0f, 0f, 0f);
            y = drawWrapped(cs, reg, 10, margin + 14, y, contentW - 14, ev.primary(), 13);
            cs.setNonStrokingColor(0.45f, 0.45f, 0.45f);
            String subLine = ev.sub() != null ? ev.sub() : ESignTimeFormat.audit(ev.ts());
            y = drawWrapped(cs, reg, 8, margin + 14, y - 1, contentW - 14, subLine, 11);
            cs.setNonStrokingColor(0f, 0f, 0f);
            y -= 9;
        }

        // ── Footer band: [org logo] Org Name  ·············  Powered by Braify e-Sign ──
        drawAuditFooter(pdf, page, cs, bold, reg, doc.getOrgId(), margin, pageW);

        cs.close();
    }

    /**
     * Branded footer for the audit report: the org logo + org name on the left, and a
     * clickable "Powered by Braify e-Sign" on the right, above a subtle divider rule.
     */
    private void drawAuditFooter(PDDocument pdf, PDPage page, PDPageContentStream cs,
                                 PDType1Font bold, PDType1Font reg,
                                 String orgId, float margin, float pageW) throws IOException {
        final float footerY = 30f;

        // Divider rule above the footer.
        cs.setStrokingColor(0.88f, 0.90f, 0.94f);
        cs.setLineWidth(0.75f);
        cs.moveTo(margin, footerY + 22); cs.lineTo(pageW - margin, footerY + 22); cs.stroke();
        cs.setStrokingColor(0f, 0f, 0f);

        // Left: org logo + name.
        float cursorX = margin;
        byte[] logoBytes = resolveLogoBytes(orgId);
        if (logoBytes != null) {
            try {
                PDImageXObject logo = PDImageXObject.createFromByteArray(pdf, logoBytes, "org-logo");
                float logoH = 24f;
                float logoW = Math.min(120f, logoH * (float) logo.getWidth() / logo.getHeight());
                cs.drawImage(logo, cursorX, footerY - 7, logoW, logoH);
                cursorX += logoW + 12;
            } catch (Exception e) {
                log.warn("Audit footer logo embed failed: {}", e.getMessage());
            }
        }
        String orgName = resolveOrgName(orgId);
        if (orgName != null && !orgName.isBlank()) {
            cs.setNonStrokingColor(0.06f, 0.09f, 0.16f);   // dark slate
            drawText(cs, bold, 12, cursorX, footerY + 2, orgName);
            cs.setNonStrokingColor(0f, 0f, 0f);
        }

        // Right: "Powered by Braify e-Sign" as a clickable link (href unchanged).
        String powered = "Powered by Braify e-Sign";
        float pSize = 9f;
        float pw = reg.getStringWidth(powered) / 1000f * pSize;
        float px = pageW - margin - pw;
        cs.setNonStrokingColor(0.42f, 0.32f, 0.91f);   // accent so it reads as a link
        drawLink(page, cs, reg, pSize, px, footerY + 2, powered, "https://braify.com/");
        cs.setNonStrokingColor(0f, 0f, 0f);
    }

    /** Org display name for the audit footer, or null. */
    private String resolveOrgName(String orgId) {
        if (orgId == null) return null;
        return orgRepository.findById(orgId).map(Organization::getName).orElse(null);
    }

    /**
     * Raster logo bytes for embedding in the PDF footer (PNG/JPEG only — SVG unsupported).
     * Tries cloud/base64 storage first, then falls back to fetching an external logo URL.
     */
    private byte[] resolveLogoBytes(String orgId) {
        if (orgId == null) return null;
        try {
            OrgBrandingService.LogoData data = brandingService.getLogoData(orgId);
            if (data != null && data.bytes() != null && data.bytes().length > 0
                    && !String.valueOf(data.contentType()).toLowerCase().contains("svg")) {
                return data.bytes();
            }
            // External URL logo (not in cloud/base64) → fetch it.
            Organization org = orgRepository.findById(orgId).orElse(null);
            String url = (org != null && org.getBranding() != null) ? org.getBranding().getLogoUrl() : null;
            if (url != null && (url.startsWith("http://") || url.startsWith("https://"))
                    && !url.toLowerCase().endsWith(".svg")) {
                java.net.URLConnection c = java.net.URI.create(url).toURL().openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(6000);
                try (var in = c.getInputStream()) {
                    return in.readAllBytes();
                }
            }
        } catch (Exception e) {
            log.warn("Audit footer logo resolve failed for org {}: {}", orgId, e.getMessage());
        }
        return null;
    }

    /** Draws text and overlays a borderless URL link annotation covering it. */
    private void drawLink(PDPage page, PDPageContentStream cs, PDType1Font font, float size,
                          float x, float y, String text, String url) throws IOException {
        drawText(cs, font, size, x, y, text);

        float w = font.getStringWidth(text) / 1000f * size;
        PDAnnotationLink link = new PDAnnotationLink();
        PDBorderStyleDictionary noBorder = new PDBorderStyleDictionary();
        noBorder.setWidth(0);
        link.setBorderStyle(noBorder);

        PDRectangle rect = new PDRectangle();
        rect.setLowerLeftX(x);
        rect.setLowerLeftY(y - 2);
        rect.setUpperRightX(x + w);
        rect.setUpperRightY(y + size);
        link.setRectangle(rect);

        PDActionURI action = new PDActionURI();
        action.setURI(url);
        link.setAction(action);

        page.getAnnotations().add(link);
    }

    private List<AuditEvent> buildAuditEvents(ESignDocument doc, List<ESignSignatureField> fields,
                                              String creatorName, String creatorEmail, String signedContentHash) {
        List<AuditEvent> events = new java.util.ArrayList<>();

        String creator = creatorName != null
                ? creatorName + (creatorEmail != null ? " (" + creatorEmail + ")" : "")
                : (creatorEmail != null ? creatorEmail : "the sender");
        if (doc.getCreatedAt() != null)
            events.add(new AuditEvent(doc.getCreatedAt(), 0.10f, 0.36f, 0.80f,
                    "Document created by " + creator, null));

        for (ESignDocument.Signatory s : effectiveSignatoriesForReport(doc)) {
            String who = (s.getName() != null ? s.getName() : "")
                    + (s.getEmail() != null ? " (" + s.getEmail() + ")" : "");
            LocalDateTime invited = s.getInvitedAt() != null ? s.getInvitedAt() : doc.getSentAt();
            if (invited != null)
                events.add(new AuditEvent(invited, 0.13f, 0.50f, 0.60f,
                        "Document emailed to " + who + " for signature", null));
            if (s.getViewedAt() != null)
                events.add(new AuditEvent(s.getViewedAt(), 0.90f, 0.45f, 0.10f,
                        "Email viewed by " + who, null));
            if (s.getConsentedAt() != null)
                events.add(new AuditEvent(s.getConsentedAt(), 0.55f, 0.35f, 0.85f,
                        "Consent to use electronic records & signatures accepted by " + who, null));
            if (s.getSignedAt() != null) {
                String sub = "Signature Date: " + ESignTimeFormat.audit(s.getSignedAt())
                        + " - Time Source: server - Signature Appearance: " + methodForSignatory(doc, fields, s);
                events.add(new AuditEvent(s.getSignedAt(), 0.13f, 0.60f, 0.30f,
                        "Document e-signed by " + who, sub));
            }
        }

        if (doc.getCompletedAt() != null)
            events.add(new AuditEvent(doc.getCompletedAt(), 0.10f, 0.55f, 0.25f,
                    "Agreement completed.", null));

        events.sort(java.util.Comparator.comparing(AuditEvent::ts,
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder())));

        // Terminal entry — appended AFTER the sort so it is always the last line in the History.
        // NOTE: this fingerprint covers the signed document content BEFORE this audit page was
        // appended (a page cannot contain the hash of the file it is part of — see stampSignatures).
        // It therefore does NOT match SHA-256 of the whole downloaded PDF. The whole-file hash used
        // for verification is shown on the document's Verify page (GET /api/esign/verify/{id}).
        LocalDateTime completedTs = doc.getCompletedAt() != null ? doc.getCompletedAt() : LocalDateTime.now();
        if (signedContentHash != null && !signedContentHash.isBlank()) {
            events.add(new AuditEvent(completedTs, 0.10f, 0.55f, 0.25f,
                    "Document signing completed",
                    "Content fingerprint (SHA-256), excludes this audit page. The whole-file hash is "
                    + "on the Verify page: " + signedContentHash));
        }

        // Public verification link — appended last so it sits directly under the completion entry.
        if (doc.getId() != null && !doc.getId().isBlank()) {
            events.add(new AuditEvent(completedTs, 0.10f, 0.36f, 0.80f,
                    "Verify this document online",
                    baseUrl + "/verify/" + doc.getId()));
        }
        return events;
    }

    /** Document signatories ordered; a synthetic single signatory for legacy docs. */
    private List<ESignDocument.Signatory> effectiveSignatoriesForReport(ESignDocument doc) {
        if (doc.getSignatories() != null && !doc.getSignatories().isEmpty())
            return doc.getSignatories().stream()
                    // Removed signers aren't on the certificate (the removal is in the in-app audit trail).
                    .filter(s -> s.getStatus() != ESignDocument.SignatoryStatus.REMOVED)
                    .sorted(java.util.Comparator.comparingInt(ESignDocument.Signatory::getSigningOrder))
                    .toList();
        return List.of(ESignDocument.Signatory.builder()
                .name(doc.getClientName()).email(doc.getClientEmail())
                .invitedAt(doc.getSentAt()).viewedAt(doc.getViewedAt()).signedAt(doc.getSubmittedAt())
                .build());
    }

    /** The signing method used by a signatory (DRAW/TYPE/UPLOAD) — from their first signed field. */
    private String methodForSignatory(ESignDocument doc, List<ESignSignatureField> fields, ESignDocument.Signatory s) {
        String firstId = (doc.getSignatories() != null && !doc.getSignatories().isEmpty())
                ? doc.getSignatories().get(0).getId() : null;
        for (ESignSignatureField f : fields) {
            if (f.getSigningMethod() == null) continue;
            if (s.getId() == null) return f.getSigningMethod().name();   // legacy: any signed field
            String owner = f.getSignatoryId() != null ? f.getSignatoryId() : firstId;
            if (s.getId().equals(owner)) return f.getSigningMethod().name();
        }
        return "N/A";
    }

    // ── PDF text helpers ──────────────────────────────────────────────────────

    private void drawText(PDPageContentStream cs, PDType1Font font, float size, float x, float y, String text) throws IOException {
        String t = safe(text);
        PDFont f = fonts().pick(font, t);
        cs.beginText();
        cs.setFont(f, size);
        cs.newLineAtOffset(x, y);
        cs.showText(fonts().clean(f, t));
        cs.endText();
    }

    private void drawRightText(PDPageContentStream cs, PDType1Font font, float size, float rightX, float y, String text) throws IOException {
        String t = safe(text);
        float w = textWidth(font, size, t);
        drawText(cs, font, size, rightX - w, y, t);
    }

    private void drawKV(PDPageContentStream cs, PDType1Font reg, PDType1Font bold,
                        float labelX, float valX, float rightX, float y, String k, String v) throws IOException {
        drawText(cs, bold, 9, labelX, y, k);
        drawText(cs, reg, 9, valX, y, ellipsize(reg, 9, safe(v), rightX - valX));
    }

    /** Word-wraps text to maxW, draws each line, and returns the y below the last line. */
    private float drawWrapped(PDPageContentStream cs, PDType1Font font, float size,
                              float x, float y, float maxW, String text, float leading) throws IOException {
        for (String line : wrap(font, size, safe(text), maxW)) {
            PDFont f = fonts().pick(font, line);
            cs.beginText();
            cs.setFont(f, size);
            cs.newLineAtOffset(x, y);
            cs.showText(fonts().clean(f, line));
            cs.endText();
            y -= leading;
        }
        return y;
    }

    private List<String> wrap(PDType1Font font, float size, String text, float maxW) throws IOException {
        List<String> lines = new java.util.ArrayList<>();
        String t = text == null ? "" : text.trim();
        if (t.isEmpty()) { lines.add(""); return lines; }
        StringBuilder cur = new StringBuilder();
        for (String w : t.split("\\s+")) {
            String cand = cur.length() == 0 ? w : cur + " " + w;
            if (textWidth(font, size, cand) <= maxW) {
                cur.setLength(0); cur.append(cand);
            } else {
                if (cur.length() > 0) { lines.add(cur.toString()); cur.setLength(0); }
                if (textWidth(font, size, w) > maxW) lines.add(ellipsize(font, size, w, maxW));
                else cur.append(w);
            }
        }
        if (cur.length() > 0) lines.add(cur.toString());
        if (lines.isEmpty()) lines.add("");
        return lines;
    }

    private String ellipsize(PDType1Font font, float size, String text, float maxW) throws IOException {
        String t = safe(text);
        if (textWidth(font, size, t) <= maxW) return t;
        while (t.length() > 1 && textWidth(font, size, t + "...") > maxW) t = t.substring(0, t.length() - 1);
        return t + "...";
    }

    private float textWidth(PDType1Font font, float size, String s) throws IOException {
        PDFont f = fonts().pick(font, s);
        return f.getStringWidth(fonts().clean(f, s)) / 1000 * size;
    }

    /**
     * Control characters become spaces. Everything else is kept (names like "José", "Łukasz",
     * "Иван") — {@link Fonts} picks a font that can draw it and replaces only what no font can.
     */
    private static String safe(String s) {
        return s == null ? "" : s.replaceAll("\\p{Cntrl}", " ");
    }

    // ── Fonts: Helvetica when it can, an embedded Unicode font when it can't ─────

    /** Per-document fonts for the stamping currently running on this thread. */
    private static final ThreadLocal<Fonts> FONTS = new ThreadLocal<>();

    private static Fonts fonts() {
        Fonts f = FONTS.get();
        return f != null ? f : Fonts.STANDARD_ONLY;
    }

    /**
     * The standard PDF fonts only cover WinAnsi; PDFBox throws on anything else ("ő", Cyrillic,
     * Greek…), which used to fail finalization permanently. Text the standard font can't encode is
     * drawn with Liberation Sans (shipped inside PDFBox, embedded as a subset), and any character
     * neither font has becomes "?" — finalization never fails on text.
     */
    static final class Fonts {
        static final String UNICODE_TTF = "/org/apache/pdfbox/resources/ttf/LiberationSans-Regular.ttf";
        static final Fonts STANDARD_ONLY = new Fonts(null);

        private final PDDocument pdf;
        private PDFont unicode;

        Fonts(PDDocument pdf) { this.pdf = pdf; }

        PDFont pick(PDFont preferred, String text) throws IOException {
            if (text == null || canEncode(preferred, text) || pdf == null) return preferred;
            return unicode();
        }

        String clean(PDFont font, String text) {
            if (text == null) return "";
            if (canEncode(font, text)) return text;
            StringBuilder sb = new StringBuilder(text.length());
            text.codePoints().forEach(cp -> {
                String ch = new String(Character.toChars(cp));
                sb.append(canEncode(font, ch) ? ch : "?");
            });
            return sb.toString();
        }

        private PDFont unicode() throws IOException {
            if (unicode == null) {
                try (var in = ESignPdfService.class.getResourceAsStream(UNICODE_TTF)) {
                    if (in == null) throw new IOException("Unicode font not found: " + UNICODE_TTF);
                    unicode = PDType0Font.load(pdf, in, true);
                }
            }
            return unicode;
        }

        static boolean canEncode(PDFont font, String text) {
            try { font.encode(text); return true; }
            catch (IllegalArgumentException | IOException e) { return false; }
        }
    }

    private String nz(String s, String def) {
        return (s == null || s.isBlank()) ? def : s;
    }

    private String statusLabel(ESignDocument.Status st) {
        if (st == null) return "-";
        return switch (st) {
            case COMPLETED, SIGNED -> "Signed";
            case PARTIALLY_SIGNED  -> "Partially signed";
            default -> st.name().charAt(0) + st.name().substring(1).toLowerCase().replace('_', ' ');
        };
    }

    private byte[] decodeBase64Image(String value) {
        // Strip data-URL prefix if present: "data:image/png;base64,<data>"
        if (value.contains(",")) {
            value = value.substring(value.indexOf(',') + 1);
        }
        return Base64.getDecoder().decode(value.trim());
    }
}
