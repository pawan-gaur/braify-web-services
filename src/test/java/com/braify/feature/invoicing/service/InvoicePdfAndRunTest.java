package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InvoicePdfAndRunTest {

    static Invoice invoice(String number) {
        return Invoice.builder().id("inv1").number(number).orgName("Acme <Health>").currency("KES")
                .periodFrom("2026-11-01").periodTo("2026-11-30").issueDate("2026-12-01").dueDate("2026-12-16")
                .seller(OrgBillingProfile.BillTo.builder().legalName("Braify Ltd").city("Nairobi").country("Kenya").taxId("P051").build())
                .billTo(OrgBillingProfile.BillTo.builder().legalName("Acme <script>alert(1)</script> Ltd").build())
                .lines(List.of(Invoice.Line.builder().type(Invoice.Line.Type.FEE).description("Monthly fee — November 2026")
                                .quantity(BigDecimal.ONE).billable(BigDecimal.ONE).unit("month").unitPrice(new BigDecimal("25000")).amount(new BigDecimal("25000.00")).build(),
                        Invoice.Line.builder().type(Invoice.Line.Type.USAGE).metric(BillingMetric.EMAILS).description("Emails sent")
                                .quantity(new BigDecimal("1394")).included(new BigDecimal("1000")).billable(new BigDecimal("394")).unit("email")
                                .unitPrice(new BigDecimal("0.5")).amount(new BigDecimal("197.00")).estimated(true).build()))
                .subtotal(new BigDecimal("25197.00"))
                .taxes(List.of(new Invoice.TaxLine("VAT", new BigDecimal("16"), new BigDecimal("4031.52"))))
                .total(new BigDecimal("29228.52"))
                .paymentInstructions("Bank: Example Bank\nAcc: 123")
                .build();
    }

    @Test void rendersAPdfWithEscapedContent() {
        InvoicePdfRenderer r = new InvoicePdfRenderer(null);
        Invoice inv = invoice("INV-2026-0001");
        String html = r.html(inv);
        assertThat(html).contains("INV-2026-0001").contains("KES 29,228.52").contains("VAT (16%)")
                .contains("&lt;script&gt;").doesNotContain("<script>alert").contains("estimated").contains("Bank: Example Bank<br/>Acc: 123");
        byte[] pdf = r.render(inv);
        assertThat(new String(pdf, 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(InvoicePdfRenderer.fileName(inv)).isEqualTo("INV-2026-0001.pdf");
    }

    @Test void draftsAreMarked() {
        Invoice d = invoice(null);
        assertThat(new InvoicePdfRenderer(null).html(d)).contains("DRAFT");
        assertThat(InvoicePdfRenderer.fileName(d)).startsWith("draft-Acme-Health-");
    }

    @Test void monthlyRunDraftsOnlyTheUninvoicedDays() {
        InvoiceService svc = mock(InvoiceService.class);
        MonthlyInvoiceRun run = new MonthlyInvoiceRun(null, svc, null, null, null, null, null);
        OrgBillingProfile p = OrgBillingProfile.builder().orgId("org1").invoiceBilling(true).billingStartDate("2026-10-20").build();
        when(svc.uncovered("org1", LocalDate.of(2026, 10, 20), LocalDate.of(2026, 10, 31)))
                .thenReturn(List.of(new InvoiceService.Period(LocalDate.of(2026, 10, 26), LocalDate.of(2026, 10, 31))));
        assertThat(run.runForOrg(p, YearMonth.of(2026, 10))).isEqualTo(1);
        verify(svc).generate("org1", LocalDate.of(2026, 10, 26), LocalDate.of(2026, 10, 31), Invoice.Origin.AUTOMATIC, null);

        // Billing started after that month → nothing.
        assertThat(run.runForOrg(p, YearMonth.of(2026, 9))).isZero();
        verify(svc, never()).uncovered(eq("org1"), eq(LocalDate.of(2026, 9, 1)), any());
    }

    @Test void creditNoteAndPaidStamp() {
        InvoicePdfRenderer r = new InvoicePdfRenderer(null);
        Invoice paid = invoice("INV-2026-0001");
        paid.setStatus(Invoice.Status.PAID);
        paid.setAmountPaid(new BigDecimal("29228.52"));
        paid.setBalance(BigDecimal.ZERO);
        assertThat(r.html(paid)).contains("PAID").contains("Balance due");
        com.braify.feature.invoicing.model.CreditNote cn = com.braify.feature.invoicing.model.CreditNote.builder()
                .number("CN-2026-0001").invoiceNumber("INV-2026-0001").currency("KES").periodFrom("2026-11-01").periodTo("2026-11-30")
                .subtotal(new BigDecimal("25197.00")).taxes(List.of(new Invoice.TaxLine("VAT", new BigDecimal("16"), new BigDecimal("4031.52"))))
                .total(new BigDecimal("29228.52")).reason("Wrong <b>price</b>").issueDate("2026-12-05")
                .seller(OrgBillingProfile.BillTo.builder().legalName("Braify Ltd").build()).billTo(OrgBillingProfile.BillTo.builder().legalName("Acme").build()).build();
        String html = r.html(cn);
        assertThat(html).contains("Credit note").contains("CN-2026-0001").contains("-KES 29,228.52").contains("&lt;b&gt;price");
        assertThat(new String(r.render(cn), 0, 5, StandardCharsets.US_ASCII)).isEqualTo("%PDF-");
        assertThat(InvoicePdfRenderer.fileName(cn)).isEqualTo("CN-2026-0001.pdf");
    }
}
