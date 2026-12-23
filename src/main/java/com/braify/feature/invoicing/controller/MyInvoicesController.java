package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.service.InvoiceAccountsService;
import com.braify.feature.invoicing.service.InvoiceExcelExporter;
import com.braify.feature.invoicing.service.InvoicePaymentService;
import com.braify.feature.invoicing.service.InvoicePdfRenderer;
import com.braify.feature.invoicing.service.InvoiceService;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * An Org Admin's invoices from Braify: issued invoices (never drafts) and credit notes of their own
 * organisation, without internal notes or price-list internals.
 */
@RestController
@RequestMapping("/api/my-invoices")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ORG_ADMIN')")
@Tag(name = "My invoices", description = "Your organisation's invoices and credit notes from Braify (Org Admin)")
public class MyInvoicesController {

    private final MongoTemplate mongo;
    private final InvoiceService invoices;
    private final InvoiceAccountsService accounts;
    private final InvoicePdfRenderer pdf;
    private final InvoiceExcelExporter excel;
    private final InvoicePaymentService payments;

    static final List<Invoice.Status> VISIBLE = List.of(Invoice.Status.ISSUED, Invoice.Status.PARTIALLY_PAID,
            Invoice.Status.PAID, Invoice.Status.OVERDUE, Invoice.Status.VOID);

    @GetMapping
    @Operation(summary = "Your organisation's issued invoices")
    public List<Map<String, Object>> list(Authentication auth) {
        Query q = Query.query(Criteria.where("orgId").is(orgOf(auth)).and("status").in(VISIBLE))
                .with(Sort.by(Sort.Direction.DESC, "issueDate")).limit(500);
        return mongo.find(q, Invoice.class).stream().map(this::withPayable).toList();
    }

    @GetMapping("/credit-notes")
    @Operation(summary = "Your organisation's credit notes")
    public List<Map<String, Object>> creditNotes(Authentication auth) {
        return accounts.creditNotes(orgOf(auth)).stream().map(cn -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("id", cn.getId());
            o.put("number", cn.getNumber());
            o.put("invoiceNumber", cn.getInvoiceNumber());
            o.put("issueDate", cn.getIssueDate());
            o.put("currency", cn.getCurrency());
            o.put("total", cn.getTotal());
            o.put("reason", cn.getReason());
            return o;
        }).toList();
    }

    @PostMapping("/{id}/pay")
    @Operation(summary = "Start an online payment of the full balance", description = "Returns what the browser needs to open the checkout.")
    public InvoicePaymentService.Checkout pay(@PathVariable String id, Authentication auth) {
        return payments.start(own(id, auth), ((UserDetailsImpl) auth.getPrincipal()).getAppUser());
    }

    @PostMapping("/{id}/pay/refresh")
    @Operation(summary = "Check with the payment provider whether this invoice was paid, and return it")
    public Map<String, Object> refreshPayment(@PathVariable String id, Authentication auth) {
        payments.refresh(own(id, auth).getId());
        return withPayable(invoices.get(id));
    }

    @GetMapping("/{id}/pdf")
    @Operation(summary = "Download one of your invoices (PDF)")
    public ResponseEntity<byte[]> invoicePdf(@PathVariable String id, Authentication auth) {
        Invoice inv = own(id, auth);
        return file(pdf.render(inv), InvoicePdfRenderer.fileName(inv), MediaType.APPLICATION_PDF);
    }

    @GetMapping("/{id}/usage.xlsx")
    @Operation(summary = "Download the usage breakdown of one of your invoices (Excel)")
    public ResponseEntity<byte[]> usage(@PathVariable String id, Authentication auth) {
        Invoice inv = own(id, auth);
        return file(excel.export(inv), InvoiceExcelExporter.fileName(inv),
                MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
    }

    @GetMapping("/credit-notes/{id}/pdf")
    @Operation(summary = "Download one of your credit notes (PDF)")
    public ResponseEntity<byte[]> creditNotePdf(@PathVariable String id, Authentication auth) {
        CreditNote cn = accounts.creditNote(id);
        if (!cn.getOrgId().equals(orgOf(auth))) throw new RuntimeException("Credit note not found");
        return file(pdf.render(cn), InvoicePdfRenderer.fileName(cn), MediaType.APPLICATION_PDF);
    }

    /** Another org's invoice or a draft looks exactly like a missing one. */
    private Invoice own(String id, Authentication auth) {
        Invoice inv = invoices.get(id);
        if (!inv.getOrgId().equals(orgOf(auth)) || !VISIBLE.contains(inv.getStatus())) throw new RuntimeException("Invoice not found");
        return inv;
    }

    private Map<String, Object> withPayable(Invoice i) {
        Map<String, Object> o = view(i);
        o.put("payableOnline", payments.payable(i));
        return o;
    }

    static Map<String, Object> view(Invoice i) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", i.getId());
        o.put("number", i.getNumber());
        o.put("status", i.getStatus());
        o.put("periodFrom", i.getPeriodFrom());
        o.put("periodTo", i.getPeriodTo());
        o.put("issueDate", i.getIssueDate());
        o.put("dueDate", i.getDueDate());
        o.put("currency", i.getCurrency());
        o.put("total", i.getTotal());
        o.put("amountPaid", i.getAmountPaid());
        o.put("balance", i.getBalance());
        o.put("creditNoteNumber", i.getCreditNoteNumber());
        return o;
    }

    private static ResponseEntity<byte[]> file(byte[] bytes, String name, MediaType type) {
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name).build().toString())
                .contentType(type).body(bytes);
    }

    private static String orgOf(Authentication auth) {
        String orgId = ((UserDetailsImpl) auth.getPrincipal()).getAppUser().getOrganizationId();
        if (orgId == null) throw new org.springframework.security.access.AccessDeniedException("No organisation");
        return orgId;
    }
}
