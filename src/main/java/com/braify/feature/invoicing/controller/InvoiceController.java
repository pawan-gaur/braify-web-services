package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.service.InvoiceExcelExporter;
import com.braify.feature.invoicing.service.InvoiceMailer;
import com.braify.feature.invoicing.service.InvoicePdfRenderer;
import com.braify.feature.invoicing.service.InvoiceService;
import com.braify.feature.user.model.AppUser;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.List;

/** Invoices — Platform Admin only. */
@RestController
@RequestMapping("/api/invoicing/invoices")
@RequiredArgsConstructor
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
@Tag(name = "Invoices", description = "Generate, review, issue and download invoices (Platform Admin)")
public class InvoiceController {

    private final InvoiceService invoices;
    private final InvoicePdfRenderer pdf;
    private final InvoiceExcelExporter excel;
    private final InvoiceMailer mailer;
    private final com.braify.feature.invoicing.service.InvoiceAccountsService accounts;
    private final com.braify.feature.invoicing.service.InvoicePaymentService onlinePayments;

    @GetMapping
    @Operation(summary = "List invoices")
    public Page<Invoice> list(@RequestParam(required = false) String orgId,
                              @RequestParam(required = false) List<Invoice.Status> status,
                              @RequestParam(required = false) String q,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                              @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                              @RequestParam(defaultValue = "0") int page,
                              @RequestParam(defaultValue = "20") int size) {
        return invoices.list(orgId, status, q, from, to, page, size);
    }

    @GetMapping("/summary")
    @Operation(summary = "Outstanding and overdue balances per currency, drafts to review")
    public java.util.Map<String, Object> summary() {
        return accounts.summary();
    }

    @GetMapping("/coverage")
    @Operation(summary = "Periods already invoiced for an organisation")
    public List<Invoice> coverage(@RequestParam String orgId) {
        return invoices.coverage(orgId);
    }

    public record GenerateRequest(String orgId,
                                  @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                  @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {}

    @PostMapping
    @Operation(summary = "Generate a draft invoice for a period (inclusive dates, UTC)")
    public Invoice generate(@RequestBody GenerateRequest body, Authentication auth) {
        if (body == null || body.orgId() == null) throw new IllegalArgumentException("Organisation is required");
        return invoices.generate(body.orgId(), body.from(), body.to(), Invoice.Origin.MANUAL, me(auth));
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get an invoice")
    public Invoice get(@PathVariable String id) {
        return invoices.get(id);
    }

    @PostMapping("/{id}/recalculate")
    @Operation(summary = "Recalculate a draft with current usage, prices and billing details")
    public Invoice recalculate(@PathVariable String id, Authentication auth) {
        return invoices.recalculate(id, me(auth));
    }

    public record UpdateRequest(String note, String internalNote, List<InvoiceService.ManualLine> manualLines) {}

    @PutMapping("/{id}")
    @Operation(summary = "Edit a draft: note, internal note and extra lines (fees, discounts, credits)")
    public Invoice update(@PathVariable String id, @RequestBody UpdateRequest body, Authentication auth) {
        return invoices.updateDraft(id, body.note(), body.internalNote(), body.manualLines(), me(auth));
    }

    @DeleteMapping("/{id}")
    @Operation(summary = "Delete a draft")
    public ResponseEntity<Void> delete(@PathVariable String id, Authentication auth) {
        invoices.deleteDraft(id, me(auth));
        return ResponseEntity.noContent().build();
    }

    public record IssueRequest(Boolean sendEmail) {}

    @PostMapping("/{id}/issue")
    @Operation(summary = "Issue a draft: assigns the number, locks it and (by default) emails it")
    public Invoice issue(@PathVariable String id, @RequestBody(required = false) IssueRequest body, Authentication auth) {
        AppUser me = me(auth);
        Invoice inv = invoices.issue(id, me);
        if (body == null || body.sendEmail() == null || body.sendEmail()) inv = email(inv, me);
        return inv;
    }

    @PostMapping("/{id}/send")
    @Operation(summary = "Email an issued invoice to the organisation's billing contacts again")
    public Invoice send(@PathVariable String id, Authentication auth) {
        Invoice inv = invoices.get(id);
        if (!inv.getStatus().issued() || inv.getStatus() == Invoice.Status.VOID) {
            throw new IllegalStateException("Only issued invoices can be emailed.");
        }
        return email(inv, me(auth));
    }

    private Invoice email(Invoice inv, AppUser me) {
        String error;
        try {
            error = mailer.send(inv, pdf.render(inv), me.getId());
        } catch (Exception e) {
            error = e.getMessage();
        }
        invoices.recordEmail(inv.getId(), error);
        return invoices.get(inv.getId());
    }

    @PostMapping("/{id}/payments")
    @Operation(summary = "Record a payment (partial allowed; never more than the balance)")
    public Invoice recordPayment(@PathVariable String id, @RequestBody com.braify.feature.invoicing.service.InvoiceAccountsService.PaymentRequest body,
                                 Authentication auth) {
        return accounts.recordPayment(id, body, me(auth));
    }

    @DeleteMapping("/{id}/payments/{paymentId}")
    @Operation(summary = "Remove a payment recorded by mistake")
    public Invoice deletePayment(@PathVariable String id, @PathVariable String paymentId, Authentication auth) {
        onlinePayments.assertRemovable(invoices.get(id), paymentId);
        return accounts.deletePayment(id, paymentId, me(auth));
    }

    public record RemindersRequest(boolean paused) {}

    @PostMapping("/{id}/reminders")
    @Operation(summary = "Pause or resume automatic payment reminders for this invoice")
    public Invoice reminders(@PathVariable String id, @RequestBody RemindersRequest body, Authentication auth) {
        return accounts.setRemindersPaused(id, body != null && body.paused(), me(auth));
    }

    public record VoidRequest(String reason, Boolean sendEmail) {}

    @PostMapping("/{id}/void")
    @Operation(summary = "Void an issued, unpaid invoice with a credit note (the period can then be invoiced again)")
    public com.braify.feature.invoicing.model.CreditNote voidInvoice(@PathVariable String id, @RequestBody VoidRequest body, Authentication auth) {
        AppUser me = me(auth);
        var cn = accounts.voidWithCreditNote(id, body != null ? body.reason() : null, me);
        if (body == null || body.sendEmail() == null || body.sendEmail()) {
            String error;
            try {
                error = mailer.sendCreditNote(cn, pdf.render(cn), me.getId());
            } catch (Exception e) {
                error = e.getMessage();
            }
            accounts.recordCreditNoteEmail(cn.getId(), error);
            cn = accounts.creditNote(cn.getId());
        }
        return cn;
    }

    @GetMapping("/{id}/pdf")
    @Operation(summary = "Download the invoice PDF (drafts are marked DRAFT)")
    public ResponseEntity<byte[]> pdf(@PathVariable String id) {
        Invoice inv = invoices.forRendering(invoices.get(id));
        return file(pdf.render(inv), InvoicePdfRenderer.fileName(inv), MediaType.APPLICATION_PDF);
    }

    @GetMapping("/{id}/usage.xlsx")
    @Operation(summary = "Download the daily usage breakdown (Excel)")
    public ResponseEntity<byte[]> usage(@PathVariable String id) {
        Invoice inv = invoices.get(id);
        return file(excel.export(inv), InvoiceExcelExporter.fileName(inv),
                MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }

    private static ResponseEntity<byte[]> file(byte[] bytes, String name, MediaType type) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .contentType(type)
                .body(bytes);
    }

    private static AppUser me(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }
}
