package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Currency;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/** Input checks and normalisation for billing settings (pure, unit-tested). */
public final class BillingValidation {

    private BillingValidation() {}

    static final int MAX_TAXES = 2;
    static final int MAX_EMAILS = 10;
    static final int MAX_TEXT = 200;
    static final int MAX_NOTE = 500;
    static final int MAX_LONG_TEXT = 2000;
    private static final Pattern EMAIL = Pattern.compile("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$");

    public static String currency(String code) {
        if (code == null || code.isBlank()) throw new IllegalArgumentException("Currency is required");
        String c = code.trim().toUpperCase(Locale.ROOT);
        try {
            Currency.getInstance(c);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unknown currency code: " + code);
        }
        return c;
    }

    public static BigDecimal amount(BigDecimal v, int maxScale, String what) {
        if (v == null) return BigDecimal.ZERO;
        if (v.signum() < 0) throw new IllegalArgumentException(what + " can't be negative");
        BigDecimal s = v.stripTrailingZeros();
        if (s.scale() > maxScale) throw new IllegalArgumentException(what + " can have at most " + maxScale + " decimals");
        if (v.compareTo(new BigDecimal("1000000000")) >= 0) throw new IllegalArgumentException(what + " is too large");
        return s.scale() < 0 ? s.setScale(0) : s;
    }

    /** Fee (2 decimals), unit prices (6 decimals), allowances ≥ 0; unknown metrics dropped. */
    public static void rateCard(RateCard c) {
        c.setCurrency(currency(c.getCurrency()));
        c.setMonthlyFee(amount(c.getMonthlyFee(), 2, "Monthly fee"));
        c.setMinimumMonthly(amount(c.getMinimumMonthly(), 2, "Monthly minimum"));
        Map<BillingMetric, RateCard.MetricPrice> clean = new EnumMap<>(BillingMetric.class);
        if (c.getMetrics() != null) {
            c.getMetrics().forEach((m, p) -> {
                if (m == null || p == null) return;
                if (p.getIncluded() < 0) throw new IllegalArgumentException(m.label + ": included units can't be negative");
                clean.put(m, RateCard.MetricPrice.builder()
                        .enabled(p.isEnabled())
                        .unitPrice(amount(p.getUnitPrice(), 6, m.label + " price"))
                        .included(p.getIncluded())
                        .build());
            });
        }
        c.setMetrics(clean);
    }

    public static List<OrgBillingProfile.Tax> taxes(List<OrgBillingProfile.Tax> in) {
        List<OrgBillingProfile.Tax> out = new ArrayList<>();
        if (in == null) return out;
        for (OrgBillingProfile.Tax t : in) {
            if (t == null || ((t.getName() == null || t.getName().isBlank()) && t.getRatePercent() == null)) continue;
            String name = text(t.getName(), 30, "Tax name");
            if (name == null) throw new IllegalArgumentException("Each tax needs a name (e.g. VAT)");
            if (t.getRatePercent() == null) throw new IllegalArgumentException(name + ": rate is required");
            BigDecimal rate = amount(t.getRatePercent(), 3, name + " rate");
            if (rate.compareTo(BigDecimal.valueOf(100)) > 0) throw new IllegalArgumentException(name + " rate can't exceed 100%");
            out.add(new OrgBillingProfile.Tax(name, rate));
        }
        if (out.size() > MAX_TAXES) throw new IllegalArgumentException("At most " + MAX_TAXES + " taxes per organisation");
        return out;
    }

    public static List<String> emails(List<String> in) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (in != null) {
            for (String e : in) {
                if (e == null || e.isBlank()) continue;
                String v = e.trim().toLowerCase(Locale.ROOT);
                if (!EMAIL.matcher(v).matches() || v.length() > 254) throw new IllegalArgumentException("Invalid email address: " + e.trim());
                out.add(v);
            }
        }
        if (out.size() > MAX_EMAILS) throw new IllegalArgumentException("At most " + MAX_EMAILS + " billing email addresses");
        return new ArrayList<>(out);
    }

    public static OrgBillingProfile.BillTo billTo(OrgBillingProfile.BillTo b) {
        if (b == null) return new OrgBillingProfile.BillTo();
        return OrgBillingProfile.BillTo.builder()
                .legalName(text(b.getLegalName(), MAX_TEXT, "Legal name"))
                .addressLine1(text(b.getAddressLine1(), MAX_TEXT, "Address line 1"))
                .addressLine2(text(b.getAddressLine2(), MAX_TEXT, "Address line 2"))
                .city(text(b.getCity(), 100, "City"))
                .state(text(b.getState(), 100, "State / region"))
                .postalCode(text(b.getPostalCode(), 30, "Postal code"))
                .country(text(b.getCountry(), 100, "Country"))
                .taxId(text(b.getTaxId(), 60, "Tax ID"))
                .build();
    }

    public static int paymentTerms(int days) {
        if (days < 0 || days > 90) throw new IllegalArgumentException("Payment terms must be between 0 and 90 days");
        return days;
    }

    /** Trimmed; blank → null; too long → error. */
    public static String text(String s, int max, String what) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        if (t.length() > max) throw new IllegalArgumentException(what + " is too long (max " + max + " characters)");
        return t;
    }
}
