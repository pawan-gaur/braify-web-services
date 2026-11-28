package com.braify.feature.invoicing.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.billing.model.OrgBilling;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SubscriptionPlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BillingProfileServiceTest {

    MongoTemplate mongo;
    RateCardService rateCards;
    BillingProfileService svc;
    Organization org;
    AppUser pa = AppUser.builder().id("pa").email("pa@x.com").role(AppUser.Role.PLATFORM_ADMIN).build();

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        rateCards = mock(RateCardService.class);
        svc = new BillingProfileService(mongo, rateCards, mock(AuditLogService.class));
        org = new Organization();
        org.setId("org1");
        org.setName("Eden Care");
        org.setSubscriptionPlan(SubscriptionPlan.ENTERPRISE);
        when(mongo.findById("org1", Organization.class)).thenReturn(org);
        when(mongo.save(any(OrgBillingProfile.class))).thenAnswer(i -> i.getArgument(0));
        when(rateCards.orgCard("org1")).thenReturn(Optional.empty());
        when(rateCards.effective(eq("org1"), anyString()))
                .thenReturn(new RateCardService.Effective(RateCard.builder().currency("KES").build(), RateCardService.Effective.PLAN_DEFAULT));
    }

    static OrgBillingProfile complete() {
        return OrgBillingProfile.builder().invoiceBilling(true).currency("kes").paymentTermsDays(15)
                .billTo(OrgBillingProfile.BillTo.builder().legalName(" Eden Care Ltd ").build())
                .billingEmails(List.of("Accounts@Eden.example")).build();
    }

    @Test void turningOnSetsTheStartDateAndNormalises() {
        OrgBillingProfile p = svc.saveByPlatformAdmin("org1", complete(), pa);
        assertThat(p.isInvoiceBilling()).isTrue();
        assertThat(p.getBillingStartDate()).isEqualTo(LocalDate.now().toString());
        assertThat(p.getCurrency()).isEqualTo("KES");
        assertThat(p.getBillTo().getLegalName()).isEqualTo("Eden Care Ltd");
        assertThat(p.getBillingEmails()).containsExactly("accounts@eden.example");
    }

    @Test void existingStartDateIsKeptAndABackdatedOneAccepted() {
        when(mongo.findById("org1", OrgBillingProfile.class)).thenReturn(OrgBillingProfile.builder().orgId("org1").billingStartDate("2026-11-01").build());
        assertThat(svc.saveByPlatformAdmin("org1", complete(), pa).getBillingStartDate()).isEqualTo("2026-11-01");
        OrgBillingProfile in = complete();
        in.setBillingStartDate("2026-10-01");
        assertThat(svc.saveByPlatformAdmin("org1", in, pa).getBillingStartDate()).isEqualTo("2026-10-01");
        in.setBillingStartDate(LocalDate.now().plusDays(1).toString());
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", in, pa)).hasMessageContaining("future");
    }

    @Test void requirementsToTurnOn() {
        OrgBillingProfile noEmail = complete();
        noEmail.setBillingEmails(List.of());
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", noEmail, pa)).hasMessageContaining("billing email");

        OrgBillingProfile noName = complete();
        noName.setBillTo(new OrgBillingProfile.BillTo());
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", noName, pa)).hasMessageContaining("legal name");

        OrgBillingProfile noCurrency = complete();
        noCurrency.setCurrency(null);
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", noCurrency, pa)).hasMessageContaining("currency");

        when(rateCards.effective(eq("org1"), anyString())).thenReturn(new RateCardService.Effective(null, RateCardService.Effective.NONE));
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", complete(), pa)).hasMessageContaining("No prices in KES");
        verify(mongo, never()).save(any(OrgBillingProfile.class));
    }

    @Test void stripeOrgsCantBeInvoiced() {
        org.setBilling(OrgBilling.builder().managedBy(OrgBilling.ManagedBy.STRIPE).build());
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", complete(), pa)).hasMessageContaining("Stripe");
    }

    @Test void savingWhileOffNeedsNothing() {
        OrgBillingProfile p = svc.saveByPlatformAdmin("org1", OrgBillingProfile.builder().paymentTermsDays(30).build(), pa);
        assertThat(p.isInvoiceBilling()).isFalse();
        assertThat(p.getBillingStartDate()).isNull();
    }

    @Test void currencyMustMatchTheOrgsOwnPrices() {
        when(rateCards.orgCard("org1")).thenReturn(Optional.of(RateCard.builder().currency("USD").build()));
        assertThatThrownBy(() -> svc.saveByPlatformAdmin("org1", complete(), pa)).hasMessageContaining("own prices are in USD");
    }

    @Test void orgAdminCanOnlyChangeBillToAndEmails() {
        OrgBillingProfile saved = OrgBillingProfile.builder().orgId("org1").invoiceBilling(true).currency("KES").paymentTermsDays(15)
                .billTo(OrgBillingProfile.BillTo.builder().legalName("Old").build()).billingEmails(List.of("a@x.com")).build();
        when(mongo.findById("org1", OrgBillingProfile.class)).thenReturn(saved);
        AppUser oa = AppUser.builder().id("oa").email("oa@eden.example").role(AppUser.Role.ORG_ADMIN).organizationId("org1").build();
        OrgBillingProfile p = svc.saveByOrgAdmin("org1", OrgBillingProfile.BillTo.builder().legalName("New Ltd").taxId("P051").build(),
                List.of("finance@eden.example"), oa);
        assertThat(p.getBillTo().getLegalName()).isEqualTo("New Ltd");
        assertThat(p.getCurrency()).isEqualTo("KES");
        assertThat(p.getPaymentTermsDays()).isEqualTo(15);
        assertThat(p.isInvoiceBilling()).isTrue();
        // While invoiced, the essentials can't be blanked.
        assertThatThrownBy(() -> svc.saveByOrgAdmin("org1", new OrgBillingProfile.BillTo(), List.of("a@x.com"), oa)).hasMessageContaining("Legal name");
        assertThatThrownBy(() -> svc.saveByOrgAdmin("org1", OrgBillingProfile.BillTo.builder().legalName("X").build(), List.of(), oa))
                .hasMessageContaining("billing email");
    }

    @Test void deletedOrgIsNotFound() {
        org.setDeleted(true);
        assertThatThrownBy(() -> svc.get("org1")).hasMessageContaining("not found");
    }
}
