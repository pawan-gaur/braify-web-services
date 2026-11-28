package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.service.InvoiceAccountsService;
import com.braify.feature.invoicing.service.InvoiceMailer;
import com.braify.feature.invoicing.service.InvoicePdfRenderer;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/** Credit notes — Platform Admin only. */
@RestController
@RequestMapping("/api/invoicing/credit-notes")
@RequiredArgsConstructor
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
@Tag(name = "Credit notes", description = "Credit notes that void issued invoices (Platform Admin)")
public class CreditNoteController {

    private final InvoiceAccountsService accounts;
    private final InvoicePdfRenderer pdf;
    private final InvoiceMailer mailer;

    @GetMapping
    @Operation(summary = "List credit notes (optionally for one organisation)")
    public List<CreditNote> list(@RequestParam(required = false) String orgId) {
        return accounts.creditNotes(orgId);
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a credit note")
    public CreditNote get(@PathVariable String id) {
        return accounts.creditNote(id);
    }

    @GetMapping("/{id}/pdf")
    @Operation(summary = "Download a credit note PDF")
    public ResponseEntity<byte[]> pdf(@PathVariable String id) {
        CreditNote cn = accounts.creditNote(id);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(InvoicePdfRenderer.fileName(cn)).build().toString())
                .contentType(MediaType.APPLICATION_PDF).body(pdf.render(cn));
    }

    @PostMapping("/{id}/send")
    @Operation(summary = "Email a credit note to the organisation's billing contacts again")
    public CreditNote send(@PathVariable String id, Authentication auth) {
        CreditNote cn = accounts.creditNote(id);
        String error;
        try {
            error = mailer.sendCreditNote(cn, pdf.render(cn), ((UserDetailsImpl) auth.getPrincipal()).getAppUser().getId());
        } catch (Exception e) {
            error = e.getMessage();
        }
        accounts.recordCreditNoteEmail(id, error);
        return accounts.creditNote(id);
    }
}
