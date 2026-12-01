package com.braify.feature.billing.service;

import com.braify.shared.SubscriptionPlan;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Stripe price ids ({@code app.billing.*}): a monthly and a yearly price per plan, plus the
 * extra-user (seat) price. Blank = not sold online. The legacy {@code pro-*} prices still map
 * existing subscriptions to the legacy Pro plan.
 */
@Getter
@Setter
@Component
@ConfigurationProperties(prefix = "app.billing")
public class StripePrices {

    private String starterMonthlyPriceId;
    private String starterYearlyPriceId;
    private String teamMonthlyPriceId;
    private String teamYearlyPriceId;
    private String businessMonthlyPriceId;
    private String businessYearlyPriceId;
    /** $10 per extra user per month (Team / Business). */
    private String seatMonthlyPriceId;
    /** $8 per extra user per month, billed yearly ($96 a year). */
    private String seatYearlyPriceId;
    /** Legacy $29 Pro (existing subscriptions only). */
    private String proMonthlyPriceId;
    private String proYearlyPriceId;

    public String planPrice(SubscriptionPlan plan, boolean yearly) {
        String id = switch (plan) {
            case STARTER  -> yearly ? starterYearlyPriceId : starterMonthlyPriceId;
            case TEAM     -> yearly ? teamYearlyPriceId : teamMonthlyPriceId;
            case BUSINESS -> yearly ? businessYearlyPriceId : businessMonthlyPriceId;
            default -> null;
        };
        return blank(id) ? null : id;
    }

    public String seatPrice(boolean yearly) {
        String id = yearly ? seatYearlyPriceId : seatMonthlyPriceId;
        return blank(id) ? null : id;
    }

    /** True for either seat price. */
    public boolean isSeatPrice(String priceId) {
        return priceId != null && (priceId.equals(seatMonthlyPriceId) || priceId.equals(seatYearlyPriceId));
    }

    /** The plan a Stripe price belongs to, or null. */
    public SubscriptionPlan planForPrice(String priceId) {
        if (blank(priceId)) return null;
        for (SubscriptionPlan p : List.of(SubscriptionPlan.STARTER, SubscriptionPlan.TEAM, SubscriptionPlan.BUSINESS)) {
            if (priceId.equals(planPrice(p, false)) || priceId.equals(planPrice(p, true))) return p;
        }
        if (priceId.equals(proMonthlyPriceId) || priceId.equals(proYearlyPriceId)) return SubscriptionPlan.PROFESSIONAL;
        return null;
    }

    /** Plans with a monthly price configured, cheapest first. */
    public List<SubscriptionPlan> purchasablePlans() {
        List<SubscriptionPlan> out = new ArrayList<>();
        for (SubscriptionPlan p : List.of(SubscriptionPlan.STARTER, SubscriptionPlan.TEAM, SubscriptionPlan.BUSINESS)) {
            if (planPrice(p, false) != null) out.add(p);
        }
        return out;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
