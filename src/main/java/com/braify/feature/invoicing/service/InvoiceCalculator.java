package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.NumberFormat;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Currency;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * Turns a period, a price list and measured usage into invoice lines and totals. Pure (no I/O).
 *
 * <ul>
 *   <li><b>Monthly fee</b>: one line per calendar month touched, prorated by days
 *       (fee × days in period ÷ days in that month).</li>
 *   <li><b>Allowances</b> are prorated the same way: included × Σ month fractions.</li>
 *   <li><b>Counted usage</b> (emails, e-sign, PDFs, SMS, API calls): max(0, quantity − allowance) × price.</li>
 *   <li><b>Peak usage</b> (users, storage) is priced per unit per month:
 *       max(0, peak − included) × price × Σ month fractions.</li>
 *   <li>Each line is rounded to the currency's minor units (2 for USD/KES, 0 for UGX…); taxes are
 *       calculated on the subtotal and rounded the same way.</li>
 * </ul>
 */
public final class InvoiceCalculator {

    private InvoiceCalculator() {}

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("d MMM", Locale.ENGLISH);
    private static final int FRACTION_SCALE = 10;

    public record Totals(BigDecimal subtotal, List<Invoice.TaxLine> taxes, BigDecimal taxTotal, BigDecimal total) {}

    /** Minor units of a currency (2 when unknown). */
    public static int scale(String currency) {
        try {
            int d = Currency.getInstance(currency).getDefaultFractionDigits();
            return d < 0 ? 2 : d;
        } catch (Exception e) {
            return 2;
        }
    }

    /** Σ over months of (days of the period in that month ÷ days in that month). 1 for a full month. */
    public static BigDecimal monthFractions(LocalDate from, LocalDate to) {
        BigDecimal sum = BigDecimal.ZERO;
        for (YearMonth ym = YearMonth.from(from); !ym.isAfter(YearMonth.from(to)); ym = ym.plusMonths(1)) {
            sum = sum.add(fraction(ym, from, to));
        }
        return sum;
    }

    private static BigDecimal fraction(YearMonth ym, LocalDate from, LocalDate to) {
        LocalDate a = from.isAfter(ym.atDay(1)) ? from : ym.atDay(1);
        LocalDate b = to.isBefore(ym.atEndOfMonth()) ? to : ym.atEndOfMonth();
        long days = ChronoUnit.DAYS.between(a, b) + 1;
        return BigDecimal.valueOf(days).divide(BigDecimal.valueOf(ym.lengthOfMonth()), FRACTION_SCALE, RoundingMode.HALF_UP);
    }

    /** Fee + usage lines (manual lines are added by the caller). */
    public static List<Invoice.Line> lines(LocalDate from, LocalDate to, RateCard card, List<UsageMeter.Measure> usage) {
        int scale = scale(card.getCurrency());
        List<Invoice.Line> out = new ArrayList<>();

        BigDecimal fee = card.getMonthlyFee() != null ? card.getMonthlyFee() : BigDecimal.ZERO;
        if (fee.signum() > 0) {
            for (YearMonth ym = YearMonth.from(from); !ym.isAfter(YearMonth.from(to)); ym = ym.plusMonths(1)) {
                BigDecimal f = fraction(ym, from, to);
                boolean full = f.compareTo(BigDecimal.ONE) == 0;
                LocalDate a = from.isAfter(ym.atDay(1)) ? from : ym.atDay(1);
                LocalDate b = to.isBefore(ym.atEndOfMonth()) ? to : ym.atEndOfMonth();
                long days = ChronoUnit.DAYS.between(a, b) + 1;
                out.add(Invoice.Line.builder()
                        .id(UUID.randomUUID().toString())
                        .type(Invoice.Line.Type.FEE)
                        .description("Monthly fee — " + (full ? ym.format(MONTH)
                                : DAY.format(a) + "–" + DAY.format(b) + " " + ym.getYear() + " (" + days + " of " + ym.lengthOfMonth() + " days)"))
                        .quantity(f.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros())
                        .billable(f.setScale(4, RoundingMode.HALF_UP).stripTrailingZeros())
                        .unit("month")
                        .unitPrice(fee)
                        .amount(fee.multiply(f).setScale(scale, RoundingMode.HALF_UP))
                        .build());
            }
        }

        BigDecimal months = monthFractions(from, to);
        Map<BillingMetric, RateCard.MetricPrice> prices = card.getMetrics();
        for (UsageMeter.Measure m : usage) {
            RateCard.MetricPrice p = prices != null ? prices.get(m.metric()) : null;
            if (p == null || !p.isEnabled()) continue;
            BigDecimal qty = m.quantity() != null ? m.quantity() : BigDecimal.ZERO;
            BigDecimal price = p.getUnitPrice() != null ? p.getUnitPrice() : BigDecimal.ZERO;
            BigDecimal included, billable, amount;
            String desc = m.metric().label;
            if (m.metric().isPeak()) {
                included = BigDecimal.valueOf(p.getIncluded());
                BigDecimal over = qty.subtract(included).max(BigDecimal.ZERO);
                billable = over.multiply(months).setScale(4, RoundingMode.HALF_UP).stripTrailingZeros();
                amount = over.multiply(price).multiply(months).setScale(scale, RoundingMode.HALF_UP);
                desc += " — highest in period" + (months.compareTo(BigDecimal.ONE) == 0 ? ""
                        : ", billed for " + plain(months.setScale(2, RoundingMode.HALF_UP)) + " month" + (months.compareTo(BigDecimal.ONE) == 0 ? "" : "s"));
            } else {
                included = BigDecimal.valueOf(p.getIncluded()).multiply(months).setScale(0, RoundingMode.HALF_UP);
                billable = qty.subtract(included).max(BigDecimal.ZERO);
                amount = billable.multiply(price).setScale(scale, RoundingMode.HALF_UP);
            }
            out.add(Invoice.Line.builder()
                    .id(UUID.randomUUID().toString())
                    .type(Invoice.Line.Type.USAGE)
                    .metric(m.metric())
                    .description(desc)
                    .quantity(qty)
                    .included(included)
                    .billable(billable)
                    .unit(m.metric().unit)
                    .unitPrice(price)
                    .amount(amount)
                    .estimated(m.estimated())
                    .note(m.note())
                    .build());
        }

        // Monthly minimum (prorated): top up fee + usage to the minimum.
        BigDecimal minimum = card.getMinimumMonthly() != null ? card.getMinimumMonthly() : BigDecimal.ZERO;
        if (minimum.signum() > 0) {
            BigDecimal floor = minimum.multiply(months).setScale(scale, RoundingMode.HALF_UP);
            BigDecimal charged = out.stream().map(Invoice.Line::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
            if (charged.compareTo(floor) < 0) {
                out.add(Invoice.Line.builder()
                        .id(UUID.randomUUID().toString())
                        .type(Invoice.Line.Type.FEE)
                        .description("Monthly minimum top-up (minimum " + money(minimum, card.getCurrency()) + " a month"
                                + (months.compareTo(BigDecimal.ONE) == 0 ? "" : ", prorated") + ")")
                        .quantity(BigDecimal.ONE)
                        .billable(BigDecimal.ONE)
                        .unit("top-up")
                        .unitPrice(floor.subtract(charged))
                        .amount(floor.subtract(charged))
                        .build());
            }
        }
        return out;
    }

    /** A manual line's amount = quantity × unit price (either may be negative for a discount / credit). */
    public static BigDecimal manualAmount(BigDecimal quantity, BigDecimal unitPrice, String currency) {
        return quantity.multiply(unitPrice).setScale(scale(currency), RoundingMode.HALF_UP);
    }

    public static Totals totals(List<Invoice.Line> lines, List<OrgBillingProfile.Tax> taxes, String currency) {
        int scale = scale(currency);
        BigDecimal subtotal = lines.stream().map(Invoice.Line::getAmount)
                .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(scale, RoundingMode.HALF_UP);
        List<Invoice.TaxLine> taxLines = new ArrayList<>();
        BigDecimal taxTotal = BigDecimal.ZERO.setScale(scale);
        if (taxes != null) {
            for (OrgBillingProfile.Tax t : taxes) {
                BigDecimal amt = subtotal.max(BigDecimal.ZERO).multiply(t.getRatePercent())
                        .divide(BigDecimal.valueOf(100), scale, RoundingMode.HALF_UP);
                taxLines.add(new Invoice.TaxLine(t.getName(), t.getRatePercent(), amt));
                taxTotal = taxTotal.add(amt);
            }
        }
        return new Totals(subtotal, taxLines, taxTotal, subtotal.add(taxTotal));
    }

    /** "KES 1,234.50" — code + grouped amount in the currency's minor units (ASCII-safe for the PDF font). */
    public static String money(BigDecimal amount, String currency) {
        NumberFormat f = NumberFormat.getNumberInstance(Locale.US);
        int s = scale(currency);
        f.setMinimumFractionDigits(s);
        f.setMaximumFractionDigits(s);
        return currency + " " + f.format(amount != null ? amount : BigDecimal.ZERO);
    }

    /** Unit prices keep their own precision ("KES 0.0015"). */
    public static String price(BigDecimal amount, String currency) {
        BigDecimal a = amount != null ? amount.stripTrailingZeros() : BigDecimal.ZERO;
        int s = Math.max(scale(currency), Math.max(0, a.scale()));
        NumberFormat f = NumberFormat.getNumberInstance(Locale.US);
        f.setMinimumFractionDigits(scale(currency));
        f.setMaximumFractionDigits(s);
        return currency + " " + f.format(a);
    }

    public static String plain(BigDecimal v) {
        if (v == null) return "0";
        BigDecimal s = v.stripTrailingZeros();
        NumberFormat f = NumberFormat.getNumberInstance(Locale.US);
        f.setMaximumFractionDigits(Math.max(0, s.scale()));
        return f.format(s);
    }
}
