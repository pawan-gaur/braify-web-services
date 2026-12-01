package com.braify.feature.billing.service;

import com.braify.feature.billing.model.OrgBilling;
import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.invoicing.service.InvoiceCalculator;
import com.braify.feature.invoicing.service.PlanPriceList;
import com.braify.feature.invoicing.service.UsageMeter;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.quota.service.QuotaService;
import com.braify.shared.SubscriptionPlan;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The new plans: Stripe price mapping, feature tiers, published price list, overage pricing. */
class PricingPlansTest {

    private static StripePrices prices() {
        StripePrices p = new StripePrices();
        p.setStarterMonthlyPriceId("price_s_m");
        p.setTeamMonthlyPriceId("price_t_m");
        p.setTeamYearlyPriceId("price_t_y");
        p.setBusinessMonthlyPriceId("price_b_m");
        p.setSeatMonthlyPriceId("price_seat_m");
        p.setProMonthlyPriceId("price_pro");
        return p;
    }

    @Test void stripePricesMapToPlans() {
        StripePrices p = prices();
        assertThat(p.planForPrice("price_t_y")).isEqualTo(SubscriptionPlan.TEAM);
        assertThat(p.planForPrice("price_b_m")).isEqualTo(SubscriptionPlan.BUSINESS);
        assertThat(p.planForPrice("price_pro")).isEqualTo(SubscriptionPlan.PROFESSIONAL);   // legacy subscriptions keep mapping
        assertThat(p.planForPrice("price_seat_m")).isNull();
        assertThat(p.isSeatPrice("price_seat_m")).isTrue();
        assertThat(p.planPrice(SubscriptionPlan.BUSINESS, true)).isNull();                  // not configured
        assertThat(p.purchasablePlans()).containsExactly(SubscriptionPlan.STARTER, SubscriptionPlan.TEAM, SubscriptionPlan.BUSINESS);
    }

    @Test void starterDoesNotGetTeamFeatures() {
        OrganizationRepository orgs = mock(OrganizationRepository.class);
        PlanAccessService access = new PlanAccessService(orgs);
        OrgBilling notGrandfathered = OrgBilling.builder().bulkGrandfathered(false).build();
        Organization starter = Organization.builder().id("o1").subscriptionPlan(SubscriptionPlan.STARTER).billing(notGrandfathered).build();
        Organization team = Organization.builder().id("o2").subscriptionPlan(SubscriptionPlan.TEAM).billing(notGrandfathered).build();
        Organization legacyPro = Organization.builder().id("o3").subscriptionPlan(SubscriptionPlan.PROFESSIONAL).billing(notGrandfathered).build();
        assertThat(access.bulkEnabled(starter)).isFalse();
        assertThat(access.sendingDomainEnabled(starter)).isFalse();
        assertThat(access.bulkEnabled(team)).isTrue();
        assertThat(access.bulkEnabled(legacyPro)).isTrue();
        when(orgs.findById("o1")).thenReturn(Optional.of(starter));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> access.requireSendingDomain("o1"))
                .hasMessageContaining("Team plan");
    }

    @Test void publishedPriceListMatchesTheProposal() {
        RateCard team = PlanPriceList.usd(SubscriptionPlan.TEAM).orElseThrow();
        assertThat(team.getMonthlyFee()).isEqualByComparingTo("59");
        assertThat(team.getMetrics().get(BillingMetric.ESIGN_DOCS).getUnitPrice()).isEqualByComparingTo("0.50");
        assertThat(team.getMetrics().get(BillingMetric.ESIGN_DOCS).getIncluded()).isEqualTo((long) SubscriptionPlan.TEAM.defaultMaxEsignPerMonth);
        assertThat(team.getMetrics().get(BillingMetric.PDFS).getIncluded()).isEqualTo((long) SubscriptionPlan.TEAM.defaultMaxDocsPerMonth);
        assertThat(team.getMetrics().get(BillingMetric.USERS).getIncluded()).isEqualTo((long) SubscriptionPlan.TEAM.includedUsers);
        RateCard business = PlanPriceList.usd(SubscriptionPlan.BUSINESS).orElseThrow();
        assertThat(business.getMetrics().get(BillingMetric.EMAILS).getIncluded()).isEqualTo((long) SubscriptionPlan.BUSINESS.defaultMaxEmailsPerMonth);
        RateCard payg = PlanPriceList.usd(SubscriptionPlan.PAY_AS_YOU_GO).orElseThrow();
        assertThat(payg.getMonthlyFee()).isEqualByComparingTo("0");
        assertThat(payg.getMinimumMonthly()).isEqualByComparingTo("20");
        assertThat(PlanPriceList.usd(SubscriptionPlan.FREE)).isEmpty();
        assertThat(PlanPriceList.usd(SubscriptionPlan.ENTERPRISE)).isEmpty();
    }

    @Test void payAsYouGoTopsUpToTheMonthlyMinimum() {
        RateCard payg = PlanPriceList.usd(SubscriptionPlan.PAY_AS_YOU_GO).orElseThrow();
        List<UsageMeter.Measure> usage = List.of(new UsageMeter.Measure(BillingMetric.ESIGN_DOCS, new BigDecimal("10"), false, null));
        List<Invoice.Line> lines = InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), payg, usage);
        BigDecimal total = lines.stream().map(Invoice.Line::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(total).isEqualByComparingTo("20.00");                                  // 10 × 0.75 = 7.50, topped up by 12.50
        assertThat(lines).anyMatch(l -> l.getDescription().startsWith("Monthly minimum top-up") && l.getAmount().compareTo(new BigDecimal("12.50")) == 0);

        List<UsageMeter.Measure> busy = List.of(new UsageMeter.Measure(BillingMetric.ESIGN_DOCS, new BigDecimal("40"), false, null));
        assertThat(InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), payg, busy))
                .noneMatch(l -> l.getDescription().startsWith("Monthly minimum"));       // 40 × 0.75 = 30 > 20
    }

    @Test void stripeOverageUsesTheOrgsAllowancesAndSkipsUnlimitedAndSeats() {
        OrgQuotaConfig cfg = OrgQuotaConfig.builder().maxDocsPerMonth(3000).maxEsignPerMonth(150).maxEmailsPerMonth(-1)
                .maxApiCallsPerMonth(20_000).maxStorageMb(25_600).allowOverage(true).build();
        RateCard card = StripeUsageBilling.overageCard(SubscriptionPlan.TEAM, cfg);
        assertThat(card.getMonthlyFee()).isEqualByComparingTo("0");
        assertThat(card.getMetrics()).doesNotContainKeys(BillingMetric.USERS, BillingMetric.EMAILS);
        assertThat(card.getMetrics().get(BillingMetric.PDFS).getIncluded()).isEqualTo(3000L);   // Platform Admin's raised allowance
        assertThat(card.getMetrics().get(BillingMetric.STORAGE_GB).getIncluded()).isEqualTo(25L);

        List<UsageMeter.Measure> usage = List.of(
                new UsageMeter.Measure(BillingMetric.ESIGN_DOCS, new BigDecimal("200"), false, null),
                new UsageMeter.Measure(BillingMetric.PDFS, new BigDecimal("2000"), false, null));
        List<Invoice.Line> lines = InvoiceCalculator.lines(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), card, usage);
        assertThat(lines).hasSize(2);
        assertThat(lines.get(0).getAmount()).isEqualByComparingTo("25.00");   // 50 extra × $0.50
        assertThat(lines.get(1).getAmount()).isEqualByComparingTo("0.00");    // within 3,000
        assertThat(StripeUsageBilling.overageCard(SubscriptionPlan.FREE, cfg)).isNull();
    }

    @Test void planDefaultsAreConsistent() {
        for (SubscriptionPlan p : SubscriptionPlan.values()) {
            if (p.overage) assertThat(p.hasTeamFeatures()).as(p + " bills overage so it must have team features").isTrue();
            if (p.defaultMaxUsers == -1 && p != SubscriptionPlan.ENTERPRISE) assertThat(p.includedUsers).isPositive();
        }
        assertThat(SubscriptionPlan.STARTER.hasTeamFeatures()).isFalse();
        assertThat(SubscriptionPlan.FREE.showsBraifyPromotion()).isTrue();
        assertThat(SubscriptionPlan.STARTER.showsBraifyPromotion()).isFalse();
        assertThat(QuotaService.ceiling(SubscriptionPlan.TEAM.defaultMaxEsignPerMonth,
                OrgQuotaConfig.builder().allowOverage(true).build())).isEqualTo(750);
    }
}
