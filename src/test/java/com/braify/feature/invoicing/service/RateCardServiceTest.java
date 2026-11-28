package com.braify.feature.invoicing.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SubscriptionPlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RateCardServiceTest {

    MongoTemplate mongo;
    RateCardService svc;
    AppUser pa = AppUser.builder().id("pa").email("pa@x.com").build();
    Organization org = new Organization();

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        svc = new RateCardService(mongo, mock(AuditLogService.class));
        org.setId("org1");
        org.setName("Eden Care");
        org.setSubscriptionPlan(SubscriptionPlan.ENTERPRISE);
        when(mongo.findById("org1", Organization.class)).thenReturn(org);
        when(mongo.save(any(RateCard.class))).thenAnswer(i -> i.getArgument(0));
    }

    void ownCard(RateCard c) {
        when(mongo.findOne(argThat((Query q) -> q != null && q.toString().contains("orgId")), eq(RateCard.class))).thenReturn(c);
    }

    void defaultCard(RateCard c) {
        when(mongo.findOne(argThat((Query q) -> q != null && q.toString().contains("PLAN_DEFAULT")), eq(RateCard.class))).thenReturn(c);
    }

    @Test void orgPricesWinOverTheDefault() {
        RateCard own = RateCard.builder().scope(RateCard.Scope.ORG).orgId("org1").currency("KES").build();
        ownCard(own);
        defaultCard(RateCard.builder().scope(RateCard.Scope.PLAN_DEFAULT).currency("KES").build());
        RateCardService.Effective e = svc.effective("org1", "KES");
        assertThat(e.source()).isEqualTo(RateCardService.Effective.ORG);
        assertThat(e.card()).isSameAs(own);
    }

    @Test void fallsBackToThePlanDefaultInTheOrgsCurrencyElseNone() {
        RateCard def = RateCard.builder().scope(RateCard.Scope.PLAN_DEFAULT).plan(SubscriptionPlan.ENTERPRISE).currency("KES").build();
        defaultCard(def);
        assertThat(svc.effective("org1", "KES").source()).isEqualTo(RateCardService.Effective.PLAN_DEFAULT);
        verify(mongo).findOne(argThat((Query q) -> q.toString().contains("ENTERPRISE") && q.toString().contains("KES")), eq(RateCard.class));
        assertThat(svc.effective("org1", null).source()).isEqualTo(RateCardService.Effective.NONE);
    }

    @Test void duplicateDefaultIsAConflict() {
        when(mongo.insert(any(RateCard.class))).thenThrow(new DuplicateKeyException("dup"));
        RateCard in = RateCard.builder().plan(SubscriptionPlan.PROFESSIONAL).currency("usd").monthlyFee(new BigDecimal("29")).build();
        assertThatThrownBy(() -> svc.createDefault(in, pa)).isInstanceOf(IllegalStateException.class).hasMessageContaining("already exists");
        assertThatThrownBy(() -> svc.createDefault(RateCard.builder().currency("USD").build(), pa)).hasMessageContaining("Plan");
    }

    @Test void orgPricesMustBeInTheBillingCurrency() {
        RateCard in = RateCard.builder().currency("USD").monthlyFee(BigDecimal.TEN).build();
        assertThatThrownBy(() -> svc.saveOrgCard("org1", in, "KES", pa)).hasMessageContaining("billing currency (KES)");
        RateCard saved = svc.saveOrgCard("org1", RateCard.builder().currency("kes").monthlyFee(BigDecimal.TEN).build(), "KES", pa);
        assertThat(saved.getScope()).isEqualTo(RateCard.Scope.ORG);
        assertThat(saved.getOrgId()).isEqualTo("org1");
        assertThat(saved.getPlan()).isNull();
    }

    @Test void cantRemoveTheOnlyPricesOfAnInvoicedOrg() {
        RateCard def = RateCard.builder().id("d1").scope(RateCard.Scope.PLAN_DEFAULT).plan(SubscriptionPlan.ENTERPRISE).currency("KES").build();
        when(mongo.findById("d1", RateCard.class)).thenReturn(def);
        when(mongo.find(any(Query.class), eq(OrgBillingProfile.class)))
                .thenReturn(List.of(OrgBillingProfile.builder().orgId("org1").invoiceBilling(true).currency("KES").build()));
        assertThatThrownBy(() -> svc.deleteDefault("d1", pa)).hasMessageContaining("Eden Care");
        verify(mongo, never()).remove(any(Object.class));

        ownCard(RateCard.builder().scope(RateCard.Scope.ORG).orgId("org1").currency("KES").build());
        svc.deleteDefault("d1", pa);   // org has its own prices → default not needed
        verify(mongo).remove(def);
    }

    @Test void cantRemoveOrgPricesWithoutADefaultToFallBackTo() {
        ownCard(RateCard.builder().scope(RateCard.Scope.ORG).orgId("org1").currency("KES").build());
        OrgBillingProfile on = OrgBillingProfile.builder().orgId("org1").invoiceBilling(true).currency("KES").build();
        assertThatThrownBy(() -> svc.deleteOrgCard("org1", on, pa)).hasMessageContaining("no default price list");
    }
}
