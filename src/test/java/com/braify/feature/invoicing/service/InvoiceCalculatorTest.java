package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class InvoiceCalculatorTest {

    static RateCard card(String currency, String fee) {
        Map<BillingMetric, RateCard.MetricPrice> m = new EnumMap<>(BillingMetric.class);
        m.put(BillingMetric.EMAILS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.5")).included(1000).build());
        m.put(BillingMetric.USERS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("500")).included(10).build());
        m.put(BillingMetric.SMS, RateCard.MetricPrice.builder().enabled(false).unitPrice(new BigDecimal("3")).build());
        return RateCard.builder().currency(currency).monthlyFee(new BigDecimal(fee)).metrics(m).build();
    }

    static List<UsageMeter.Measure> usage(long emails, long users) {
        return List.of(new UsageMeter.Measure(BillingMetric.EMAILS, BigDecimal.valueOf(emails), false, null),
                new UsageMeter.Measure(BillingMetric.USERS, BigDecimal.valueOf(users), true, "today's value"),
                new UsageMeter.Measure(BillingMetric.SMS, BigDecimal.valueOf(99), false, null),
                new UsageMeter.Measure(BillingMetric.PDFS, BigDecimal.valueOf(5), false, null));   // not priced
    }

    static Invoice.Line line(List<Invoice.Line> l, Invoice.Line.Type t, BillingMetric m) {
        return l.stream().filter(x -> x.getType() == t && (m == null || x.getMetric() == m)).findFirst().orElseThrow();
    }

    @Test void fullMonth() {
        List<Invoice.Line> l = InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), card("KES", "25000"), usage(1394, 14));
        assertThat(l).hasSize(3);   // fee + emails + users (SMS disabled, PDFs unpriced)
        Invoice.Line fee = line(l, Invoice.Line.Type.FEE, null);
        assertThat(fee.getAmount()).isEqualByComparingTo("25000.00");
        assertThat(fee.getDescription()).isEqualTo("Monthly fee — November 2026");
        Invoice.Line emails = line(l, Invoice.Line.Type.USAGE, BillingMetric.EMAILS);
        assertThat(emails.getIncluded()).isEqualByComparingTo("1000");
        assertThat(emails.getBillable()).isEqualByComparingTo("394");
        assertThat(emails.getAmount()).isEqualByComparingTo("197.00");
        Invoice.Line users = line(l, Invoice.Line.Type.USAGE, BillingMetric.USERS);
        assertThat(users.getAmount()).isEqualByComparingTo("2000.00");   // (14 − 10) × 500
        assertThat(users.isEstimated()).isTrue();
    }

    @Test void partialMonthProratesFeeAndAllowances() {
        // 16–30 Nov = 15 of 30 days = half a month.
        List<Invoice.Line> l = InvoiceCalculator.lines(LocalDate.of(2026, 11, 16), LocalDate.of(2026, 11, 30), card("KES", "25000"), usage(700, 14));
        assertThat(line(l, Invoice.Line.Type.FEE, null).getAmount()).isEqualByComparingTo("12500.00");
        assertThat(line(l, Invoice.Line.Type.FEE, null).getDescription()).contains("16 Nov–30 Nov 2026 (15 of 30 days)");
        Invoice.Line emails = line(l, Invoice.Line.Type.USAGE, BillingMetric.EMAILS);
        assertThat(emails.getIncluded()).isEqualByComparingTo("500");
        assertThat(emails.getAmount()).isEqualByComparingTo("100.00");   // 200 × 0.5
        assertThat(line(l, Invoice.Line.Type.USAGE, BillingMetric.USERS).getAmount()).isEqualByComparingTo("1000.00");   // 4 × 500 × 0.5
    }

    @Test void spanningTwoMonthsGetsOneFeeLinePerMonth() {
        // 15 Oct–14 Nov: 17/31 of October + 14/30 of November.
        List<Invoice.Line> l = InvoiceCalculator.lines(LocalDate.of(2026, 10, 15), LocalDate.of(2026, 11, 14), card("USD", "310"), List.of());
        assertThat(l).hasSize(2);
        assertThat(l.get(0).getAmount()).isEqualByComparingTo("170.00");   // 310 × 17/31
        assertThat(l.get(1).getAmount()).isEqualByComparingTo("144.67");   // 310 × 14/30
        assertThat(InvoiceCalculator.monthFractions(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31))).isEqualByComparingTo("3");
    }

    @Test void usageWithinAllowanceIsZero() {
        Invoice.Line emails = line(InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), card("KES", "0"), usage(10, 3)),
                Invoice.Line.Type.USAGE, BillingMetric.EMAILS);
        assertThat(emails.getBillable()).isEqualByComparingTo("0");
        assertThat(emails.getAmount()).isEqualByComparingTo("0");
    }

    @Test void zeroDecimalCurrencyRoundsToWholeUnits() {
        assertThat(InvoiceCalculator.scale("UGX")).isZero();
        Invoice.Line fee = InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 10), card("UGX", "100000"), List.of()).get(0);
        assertThat(fee.getAmount().toPlainString()).isEqualTo("33333");
        assertThat(InvoiceCalculator.money(new BigDecimal("1234567"), "UGX")).isEqualTo("UGX 1,234,567");
        assertThat(InvoiceCalculator.money(new BigDecimal("1234.5"), "KES")).isEqualTo("KES 1,234.50");
        assertThat(InvoiceCalculator.price(new BigDecimal("0.0015"), "USD")).isEqualTo("USD 0.0015");
    }

    @Test void taxesOnTheSubtotalAndManualDiscounts() {
        List<Invoice.Line> lines = new java.util.ArrayList<>(List.of(
                Invoice.Line.builder().amount(new BigDecimal("1000.00")).build(),
                Invoice.Line.builder().amount(InvoiceCalculator.manualAmount(BigDecimal.ONE, new BigDecimal("-100"), "KES")).build()));
        InvoiceCalculator.Totals t = InvoiceCalculator.totals(lines,
                List.of(new OrgBillingProfile.Tax("CGST", new BigDecimal("9")), new OrgBillingProfile.Tax("SGST", new BigDecimal("9"))), "KES");
        assertThat(t.subtotal()).isEqualByComparingTo("900.00");
        assertThat(t.taxes()).extracting(Invoice.TaxLine::getAmount).allSatisfy(a -> assertThat(a).isEqualByComparingTo("81.00"));
        assertThat(t.total()).isEqualByComparingTo("1062.00");
        // A negative subtotal never produces negative tax.
        InvoiceCalculator.Totals neg = InvoiceCalculator.totals(List.of(Invoice.Line.builder().amount(new BigDecimal("-5")).build()),
                List.of(new OrgBillingProfile.Tax("VAT", new BigDecimal("16"))), "KES");
        assertThat(neg.taxTotal()).isEqualByComparingTo("0");
    }
}
