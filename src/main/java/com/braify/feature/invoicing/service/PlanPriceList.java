package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.shared.SubscriptionPlan;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

/**
 * The published USD price list per plan (architecture/PRICING_PLAN.md): monthly fee, what each plan
 * includes and the price of extra usage. Mirrored in the frontend ({@code src/utils/plans.js}).
 *
 * <p>On startup the USD list for each sold plan is created as that plan's default price list
 * ({@code PLAN_DEFAULT} rate card) when it doesn't exist yet — an existing one (possibly edited by a
 * Platform Admin) is never overwritten. Stripe overage charges use these built-in prices.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlanPriceList {

    public static final String CURRENCY = "USD";

    private final MongoTemplate mongo;

    /** Built-in USD price list for a plan; empty for plans without one (Free, Enterprise). */
    public static Optional<RateCard> usd(SubscriptionPlan plan) {
        return switch (plan) {
            case STARTER -> Optional.of(card("19", "0", Map.of()));
            case PROFESSIONAL -> Optional.of(card("29", "0", Map.of()));
            case TEAM -> Optional.of(card("59", "0", Map.of(
                    BillingMetric.ESIGN_DOCS, p("0.50", 150),
                    BillingMetric.PDFS,       p("0.02", 1_500),
                    BillingMetric.EMAILS,     p("0.001", 15_000),
                    BillingMetric.API_CALLS,  p("0.0005", 20_000),
                    BillingMetric.STORAGE_GB, p("0.20", 25),
                    BillingMetric.USERS,      p("10", 5),
                    BillingMetric.SMS,        p("0.08", 0))));
            case BUSINESS -> Optional.of(card("199", "0", Map.of(
                    BillingMetric.ESIGN_DOCS, p("0.35", 750),
                    BillingMetric.PDFS,       p("0.015", 7_500),
                    BillingMetric.EMAILS,     p("0.0008", 75_000),
                    BillingMetric.API_CALLS,  p("0.0004", 150_000),
                    BillingMetric.STORAGE_GB, p("0.15", 100),
                    BillingMetric.USERS,      p("10", 15),
                    BillingMetric.SMS,        p("0.08", 0))));
            case PAY_AS_YOU_GO -> Optional.of(card("0", "20", Map.of(
                    BillingMetric.ESIGN_DOCS, p("0.75", 0),
                    BillingMetric.PDFS,       p("0.03", 0),
                    BillingMetric.EMAILS,     p("0.0012", 0),
                    BillingMetric.API_CALLS,  p("0.0005", 0),
                    BillingMetric.STORAGE_GB, p("0.20", 0),
                    BillingMetric.USERS,      p("8", 2),
                    BillingMetric.SMS,        p("0.08", 0))));
            default -> Optional.empty();
        };
    }

    /** Price of one extra unit of {@code metric} on {@code plan} (USD), or null when not sold. */
    public static BigDecimal unitPrice(SubscriptionPlan plan, BillingMetric metric) {
        return usd(plan).map(c -> c.getMetrics().get(metric)).map(RateCard.MetricPrice::getUnitPrice).orElse(null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void seedDefaults() {
        for (SubscriptionPlan plan : SubscriptionPlan.values()) {
            usd(plan).ifPresent(card -> {
                try {
                    if (mongo.exists(org.springframework.data.mongodb.core.query.Query.query(
                            org.springframework.data.mongodb.core.query.Criteria.where("scope").is(RateCard.Scope.PLAN_DEFAULT)
                                    .and("plan").is(plan).and("currency").is(CURRENCY)), RateCard.class)) return;
                    card.setScope(RateCard.Scope.PLAN_DEFAULT);
                    card.setPlan(plan);
                    card.setCreatedAt(LocalDateTime.now());
                    card.setUpdatedAt(LocalDateTime.now());
                    card.setUpdatedBy("system (published price list)");
                    mongo.insert(card);
                    log.info("Created the default {} price list for {}", CURRENCY, plan);
                } catch (DuplicateKeyException raced) {
                    // another instance created it
                } catch (Exception e) {
                    log.warn("Couldn't create the default price list for {}: {}", plan, e.getMessage());
                }
            });
        }
    }

    private static RateCard card(String fee, String minimum, Map<BillingMetric, RateCard.MetricPrice> metrics) {
        return RateCard.builder()
                .currency(CURRENCY)
                .monthlyFee(new BigDecimal(fee))
                .minimumMonthly(new BigDecimal(minimum))
                .metrics(new EnumMap<>(metrics.isEmpty() ? new EnumMap<>(BillingMetric.class) : metrics))
                .build();
    }

    private static RateCard.MetricPrice p(String unitPrice, long included) {
        return RateCard.MetricPrice.builder().enabled(true).unitPrice(new BigDecimal(unitPrice)).included(included).build();
    }
}
