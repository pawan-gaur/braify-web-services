package com.braify.feature.billing.service;

import com.braify.feature.billing.model.OrgBilling;
import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.invoicing.service.InvoiceCalculator;
import com.braify.feature.invoicing.service.PlanPriceList;
import com.braify.feature.invoicing.service.UsageMeter;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.quota.service.QuotaService;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.shared.SchedulerLock;
import com.braify.shared.SubscriptionPlan;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.Document;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * Stripe side of the Team / Business pricing:
 * <ul>
 *   <li><b>Extra users</b> (hourly): the subscription's extra-user item quantity follows
 *       {@code active users − included users} (prorated by Stripe).</li>
 *   <li><b>Extra usage</b> (2nd of the month, 06:00 UTC): last calendar month's usage above the
 *       allowances, priced from {@link PlanPriceList}, is added as invoice items and billed
 *       straight away on one "Extra usage — Month YYYY" invoice. Each (org, month) is charged
 *       once: a {@code billing_overage_runs} row is inserted before calling Stripe.</li>
 * </ul>
 * Orgs paying by invoice (invoicing module) get the same charges from their price list there.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class StripeUsageBilling {

    private static final DateTimeFormatter MONTH = DateTimeFormatter.ofPattern("MMMM yyyy", Locale.ENGLISH);

    private final MongoTemplate     mongo;
    private final StripeClient      stripe;
    private final StripePrices      prices;
    private final QuotaService      quotaService;
    private final UsageMeter        usageMeter;
    private final AppUserRepository users;
    private final SchedulerLock     schedulerLock;
    private final ErrorReporter     errorReporter;

    @Value("${app.billing.overage-enabled:true}")
    private boolean overageEnabled;

    /** One row per org and month charged (or attempted) — the double-charge guard. */
    @Document(collection = "billing_overage_runs")
    public record OverageRun(@Id String id, String orgId, String period, String status, long amountCents,
                             String invoiceId, String error, LocalDateTime at) {}

    // ── Extra users ──────────────────────────────────────────────────────────

    @Scheduled(cron = "0 7 * * * *", zone = "UTC")
    public void syncSeatsJob() {
        if (!stripe.isConfigured()) return;
        schedulerLock.runLocked("stripe-seat-sync", Duration.ofMinutes(30), () -> {
            for (Organization org : liveSubscriptions()) {
                try {
                    syncSeats(org);
                } catch (Exception e) {
                    log.error("Seat sync failed for org {}: {}", org.getId(), e.getMessage());
                    errorReporter.reportJob("Stripe extra-user sync", e, org.getId());
                }
            }
        });
    }

    /** Sets the extra-user item to the current number of users above the included ones. Returns the new quantity. */
    long syncSeats(Organization org) {
        SubscriptionPlan plan = org.getSubscriptionPlan();
        OrgBilling b = org.getBilling();
        if (plan == null || plan.defaultMaxUsers != -1 || plan.includedUsers <= 0 || b.getSubscriptionId() == null) return 0;
        OrgQuotaConfig cfg = quotaService.getConfig(org.getId());
        long included = QuotaService.includedUsers(cfg);
        long desired = included < 0 ? 0 : Math.max(0, users.countByOrganizationIdAndActiveTrue(org.getId()) - included);

        JsonNode sub = stripe.getSubscription(b.getSubscriptionId());
        JsonNode seatItem = null;
        boolean yearly = "YEAR".equalsIgnoreCase(b.getInterval());
        for (JsonNode item : sub.path("items").path("data")) {
            if (prices.isSeatPrice(item.path("price").path("id").asText(null))) seatItem = item;
        }
        long current = seatItem != null ? seatItem.path("quantity").asLong(0) : 0;
        if (current == desired) return desired;
        String key = "seats-" + b.getSubscriptionId() + "-" + UUID.randomUUID();
        if (seatItem == null) {
            String seatPrice = prices.seatPrice(yearly);
            if (seatPrice == null) { log.warn("No extra-user price configured — org {} has {} extra users unbilled", org.getId(), desired); return current; }
            stripe.addSubscriptionItem(b.getSubscriptionId(), seatPrice, desired, key);
        } else if (desired == 0) {
            stripe.deleteSubscriptionItem(seatItem.path("id").asText());
        } else {
            stripe.setSubscriptionItemQuantity(seatItem.path("id").asText(), desired, key);
        }
        log.info("Billing: org {} extra users {} → {}", org.getId(), current, desired);
        return desired;
    }

    // ── Extra usage ──────────────────────────────────────────────────────────

    @Scheduled(cron = "0 0 6 2 * *", zone = "UTC")
    public void chargeLastMonthJob() {
        if (!overageEnabled || !stripe.isConfigured()) return;
        YearMonth month = YearMonth.now().minusMonths(1);
        schedulerLock.runLocked("stripe-overage-" + month, Duration.ofHours(3), () -> {
            for (Organization org : liveSubscriptions()) {
                if (org.getSubscriptionPlan() == null || !org.getSubscriptionPlan().overage) continue;
                try {
                    chargeOverage(org, month);
                } catch (Exception e) {
                    log.error("Extra-usage billing failed for org {} ({}): {}", org.getId(), month, e.getMessage());
                    errorReporter.reportJob("Stripe extra-usage billing", e, org.getId());
                }
            }
        });
    }

    /** Charges {@code month}'s usage above the allowances. Returns the amount charged in cents (0 = nothing). */
    long chargeOverage(Organization org, YearMonth month) {
        List<Invoice.Line> lines = overageLines(org, month);
        long cents = lines.stream().map(Invoice.Line::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add)
                .movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
        if (cents <= 0) return 0;

        String runId = org.getId() + ":" + month;
        try {
            mongo.insert(new OverageRun(runId, org.getId(), month.toString(), "STARTED", cents, null, null, LocalDateTime.now()));
        } catch (DuplicateKeyException already) {
            log.info("Extra usage for org {} ({}) was already charged — skipping", org.getId(), month);
            return 0;
        }
        String customer = org.getBilling().getCustomerId();
        String label = month.format(MONTH);
        try {
            int i = 0;
            for (Invoice.Line l : lines) {
                long amount = l.getAmount().movePointRight(2).setScale(0, RoundingMode.HALF_UP).longValueExact();
                if (amount <= 0) continue;
                String desc = l.getMetric().label + " above plan — " + InvoiceCalculator.plain(l.getBillable()) + " "
                        + l.getMetric().units(l.getBillable()) + " × " + InvoiceCalculator.price(l.getUnitPrice(), PlanPriceList.CURRENCY)
                        + " (" + label + ")";
                stripe.createInvoiceItem(customer, amount, PlanPriceList.CURRENCY, desc, org.getId(), "overage-" + runId + "-" + (i++));
            }
            JsonNode inv = stripe.createInvoiceForPendingItems(customer, "Extra usage — " + label, org.getId(), "overage-invoice-" + runId);
            mongo.save(new OverageRun(runId, org.getId(), month.toString(), "INVOICED", cents, inv.path("id").asText(null), null, LocalDateTime.now()));
            log.info("Billing: org {} charged {} cents extra usage for {}", org.getId(), cents, month);
            return cents;
        } catch (RuntimeException e) {
            mongo.save(new OverageRun(runId, org.getId(), month.toString(), "FAILED", cents, null, e.getMessage(), LocalDateTime.now()));
            throw e;
        }
    }

    /** Usage lines above the org's allowances for a calendar month (seats are billed by Stripe, not here). */
    List<Invoice.Line> overageLines(Organization org, YearMonth month) {
        RateCard card = overageCard(org.getSubscriptionPlan(), quotaService.getConfig(org.getId()));
        if (card == null) return List.of();
        LocalDate from = month.atDay(1), to = month.atEndOfMonth();
        List<Invoice.Line> out = new ArrayList<>();
        for (Invoice.Line l : InvoiceCalculator.lines(from, to, card, usageMeter.measure(org.getId(), from, to))) {
            if (l.getType() == Invoice.Line.Type.USAGE && l.getAmount().signum() > 0) out.add(l);
        }
        return out;
    }

    /**
     * The plan's USD prices with allowances from the org's quota config (so a Platform Admin's
     * raised allowance is honoured); no fee, no minimum and no users (seats are a Stripe item).
     * Unlimited allowances (-1) aren't charged.
     */
    static RateCard overageCard(SubscriptionPlan plan, OrgQuotaConfig cfg) {
        RateCard base = plan != null ? PlanPriceList.usd(plan).orElse(null) : null;
        if (base == null) return null;
        EnumMap<BillingMetric, RateCard.MetricPrice> metrics = new EnumMap<>(BillingMetric.class);
        put(metrics, base, BillingMetric.PDFS, cfg.getMaxDocsPerMonth());
        put(metrics, base, BillingMetric.ESIGN_DOCS, cfg.getMaxEsignPerMonth() != null ? cfg.getMaxEsignPerMonth() : -1);
        put(metrics, base, BillingMetric.EMAILS, QuotaService.emailLimit(cfg));
        put(metrics, base, BillingMetric.API_CALLS, cfg.getMaxApiCallsPerMonth());
        put(metrics, base, BillingMetric.STORAGE_GB, cfg.getMaxStorageMb() == -1 ? -1 : cfg.getMaxStorageMb() / 1024);
        put(metrics, base, BillingMetric.SMS, 0);
        return RateCard.builder().currency(PlanPriceList.CURRENCY).monthlyFee(BigDecimal.ZERO)
                .minimumMonthly(BigDecimal.ZERO).metrics(metrics).build();
    }

    private static void put(EnumMap<BillingMetric, RateCard.MetricPrice> out, RateCard base, BillingMetric m, long included) {
        RateCard.MetricPrice p = base.getMetrics().get(m);
        if (p == null || included < 0) return;
        out.put(m, RateCard.MetricPrice.builder().enabled(true).unitPrice(p.getUnitPrice()).included(included).build());
    }

    private List<Organization> liveSubscriptions() {
        return mongo.find(Query.query(Criteria.where("billing.managedBy").is("STRIPE")
                .and("billing.status").in("ACTIVE", "PAST_DUE")
                .and("billing.customerId").ne(null)
                .and("deleted").ne(true)), Organization.class);
    }
}
