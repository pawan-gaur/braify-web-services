package com.braify.feature.invoicing.model;

import com.braify.shared.SubscriptionPlan;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.EnumMap;
import java.util.Map;

/**
 * Prices used to build an invoice. Either a platform default for a plan in one currency
 * ({@link Scope#PLAN_DEFAULT}) or an organisation's own negotiated prices ({@link Scope#ORG},
 * at most one per org), which replaces the default entirely.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "billing_rate_cards")
@CompoundIndex(name = "uniq_plan_currency", def = "{'scope': 1, 'plan': 1, 'currency': 1}",
        unique = true, partialFilter = "{ 'scope': 'PLAN_DEFAULT' }")
public class RateCard {

    public enum Scope { PLAN_DEFAULT, ORG }

    @Id
    private String id;
    private Scope scope;

    /** PLAN_DEFAULT only. */
    private SubscriptionPlan plan;
    /** ORG only (unique among ORG cards). */
    @Indexed(unique = true, sparse = true)
    private String orgId;

    /** ISO 4217, e.g. USD, KES, INR. */
    private String currency;

    /** Fixed monthly fee (prorated by days for partial periods). */
    @Builder.Default
    private BigDecimal monthlyFee = BigDecimal.ZERO;

    /**
     * Minimum charged per month (prorated like the fee): when fee + usage for a month comes to less,
     * a top-up line makes up the difference. 0 = none (Pay as you go uses $20).
     */
    @Builder.Default
    private BigDecimal minimumMonthly = BigDecimal.ZERO;

    /** Priced usage; a metric missing or disabled here is not charged. */
    @Builder.Default
    private Map<BillingMetric, MetricPrice> metrics = new EnumMap<>(BillingMetric.class);

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String updatedBy;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class MetricPrice {
        @Builder.Default
        private boolean enabled = true;
        /** Price per unit (up to 6 decimals, e.g. 0.0015 per email). */
        @Builder.Default
        private BigDecimal unitPrice = BigDecimal.ZERO;
        /** Units included per month before charging (prorated for partial periods); 0 = none. */
        @Builder.Default
        private long included = 0;
    }
}
