package com.braify.feature.invoicing.service;
import com.braify.feature.invoicing.model.*;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.assertThat;
/** Realistic invoices must fit on one A4 page. */
class InvoicePdfLayoutTest {
    static Invoice eden(int extraLines) {
        Invoice inv = InvoicePdfAndRunTest.invoice(null);
        inv.setOrgName("Eden Care"); inv.setCurrency("USD"); inv.setBrandColor("#4F46E5");
        inv.setSeller(OrgBillingProfile.BillTo.builder().legalName("Braify Labs").addressLine1("140").addressLine2("Nazim Pura Bhoor").city("Bulandshahr").state("Uttar Pradesh").postalCode("203001").country("India").taxId("BATPG2713G").build());
        inv.setSellerEmail("support@braify.com"); inv.setSellerPhone("+91955731333"); inv.setSellerWebsite("https://braify.com/");
        inv.setBillTo(OrgBillingProfile.BillTo.builder().legalName("Eden Care").build());
        inv.setBillingEmails(List.of("accounts@edencare.example"));
        inv.setPeriodFrom("2026-07-01"); inv.setPeriodTo("2026-07-31");
        Map<BillingMetric, RateCard.MetricPrice> m = new EnumMap<>(BillingMetric.class);
        m.put(BillingMetric.EMAILS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.002")).included(100).build());
        m.put(BillingMetric.ESIGN_DOCS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.70")).included(100).build());
        m.put(BillingMetric.PDFS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.005")).included(100).build());
        m.put(BillingMetric.SMS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.32")).included(50).build());
        m.put(BillingMetric.API_CALLS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.20")).included(100).build());
        m.put(BillingMetric.USERS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("10")).included(10).build());
        m.put(BillingMetric.STORAGE_GB, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("5")).included(1).build());
        List<Invoice.Line> lines = new ArrayList<>(InvoiceCalculator.lines(java.time.LocalDate.of(2026,7,1), java.time.LocalDate.of(2026,7,31),
            RateCard.builder().currency("USD").monthlyFee(new BigDecimal("129")).metrics(m).build(),
            List.of(new UsageMeter.Measure(BillingMetric.EMAILS, BigDecimal.ZERO, true, null),
                    new UsageMeter.Measure(BillingMetric.ESIGN_DOCS, new BigDecimal("18"), false, null),
                    new UsageMeter.Measure(BillingMetric.PDFS, new BigDecimal("5"), false, null),
                    new UsageMeter.Measure(BillingMetric.SMS, BigDecimal.ZERO, false, null),
                    new UsageMeter.Measure(BillingMetric.API_CALLS, BigDecimal.ZERO, false, null),
                    new UsageMeter.Measure(BillingMetric.USERS, new BigDecimal("14"), true, null),
                    new UsageMeter.Measure(BillingMetric.STORAGE_GB, new BigDecimal("0.01"), true, null))));
        for (int i = 0; i < extraLines; i++) lines.add(InvoiceService.manualLine(new InvoiceService.ManualLine("Extra service " + i, BigDecimal.ONE, BigDecimal.TEN), "USD"));
        inv.setLines(lines);
        InvoiceService.applyTotals(inv, List.of(new OrgBillingProfile.Tax("CGST", new BigDecimal("9")), new OrgBillingProfile.Tax("SGST", new BigDecimal("9"))));
        inv.setNote("PO 4500012345");
        inv.setPaymentInstructions("Require Bank Transfer.\nA/C Name : Braify Labs\nA/C No : 4568001500003871\nIFSC Code : PUNB0456800\nSwift Code : PUNBINBBXXX");
        inv.setStandardNotes(List.of("Please make the payment by the due date mentioned above using the payment details provided.",
            "A late fee of $200 will be applied for payments received after the due date."));
        inv.setFooterNote("We appreciate you to trust us");
        return inv;
    }
    @Test void aTypicalInvoiceIsOnePage() {
        InvoicePdfRenderer r = new InvoicePdfRenderer(null);
        assertThat(InvoicePdfRenderer.pages(r.render(eden(0)))).isEqualTo(1);
        assertThat(InvoicePdfRenderer.pages(r.render(eden(12)))).isEqualTo(1);   // denser layout used when needed
    }
}
