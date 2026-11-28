package com.braify.feature.invoicing.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.InvoiceSettings;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static com.braify.feature.invoicing.service.InvoiceService.Period;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InvoiceServiceTest {

    MongoTemplate mongo;
    UsageMeter meter;
    RateCardService rateCards;
    InvoiceSettingsService settings;
    InvoiceService svc;
    AppUser pa = AppUser.builder().id("pa").email("pa@x.com").build();
    OrgBillingProfile profile;

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        meter = mock(UsageMeter.class);
        rateCards = mock(RateCardService.class);
        settings = mock(InvoiceSettingsService.class);
        svc = new InvoiceService(mongo, meter, rateCards, settings, mock(AuditLogService.class));
        profile = OrgBillingProfile.builder().orgId("org1").invoiceBilling(true).billingStartDate("2026-10-15").currency("KES")
                .paymentTermsDays(15).billTo(OrgBillingProfile.BillTo.builder().legalName("Acme Ltd").build())
                .billingEmails(List.of("ap@acme.example")).invoiceNote("PO 77").build();
        when(mongo.findById("org1", OrgBillingProfile.class)).thenReturn(profile);
        Organization org = new Organization();
        org.setId("org1");
        org.setName("Acme");
        when(mongo.findById("org1", Organization.class)).thenReturn(org);
        when(rateCards.effective(eq("org1"), eq("KES"))).thenReturn(new RateCardService.Effective(
                RateCard.builder().currency("KES").monthlyFee(new BigDecimal("3100")).build(), RateCardService.Effective.PLAN_DEFAULT));
        when(meter.measure(anyString(), any(), any())).thenReturn(List.of());
        when(settings.get()).thenReturn(InvoiceSettings.builder().seller(OrgBillingProfile.BillTo.builder().legalName("Braify Ltd").build()).build());
        // lock acquired
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), eq(OrgBillingProfile.class))).thenReturn(profile);
        when(mongo.insert(any(Invoice.class))).thenAnswer(i -> { Invoice v = i.getArgument(0); v.setId("inv1"); return v; });
    }

    @Test void gapsBetweenExistingInvoices() {
        LocalDate a = LocalDate.of(2026, 11, 1), b = LocalDate.of(2026, 11, 30);
        assertThat(InvoiceService.gaps(a, b, List.of())).containsExactly(new Period(a, b));
        assertThat(InvoiceService.gaps(a, b, List.of(new Period(a, LocalDate.of(2026, 11, 15)))))
                .containsExactly(new Period(LocalDate.of(2026, 11, 16), b));
        assertThat(InvoiceService.gaps(a, b, List.of(new Period(LocalDate.of(2026, 11, 10), LocalDate.of(2026, 11, 12)),
                new Period(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 11, 3)))))
                .containsExactly(new Period(LocalDate.of(2026, 11, 4), LocalDate.of(2026, 11, 9)), new Period(LocalDate.of(2026, 11, 13), b));
        assertThat(InvoiceService.gaps(a, b, List.of(new Period(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 12, 31))))).isEmpty();
    }

    @Test void generateClampsToTheBillingStartAndSnapshots() {
        Invoice inv = svc.generate("org1", LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31), Invoice.Origin.MANUAL, pa);
        assertThat(inv.getPeriodFrom()).isEqualTo("2026-10-15");
        assertThat(inv.getStatus()).isEqualTo(Invoice.Status.DRAFT);
        assertThat(inv.getNumber()).isNull();
        assertThat(inv.getNote()).isEqualTo("PO 77");
        assertThat(inv.getSeller().getLegalName()).isEqualTo("Braify Ltd");
        assertThat(inv.getBillTo().getLegalName()).isEqualTo("Acme Ltd");
        assertThat(inv.getLines()).singleElement().satisfies(l -> assertThat(l.getAmount()).isEqualByComparingTo("1700.00"));   // 3100 × 17/31
        verify(mongo).updateFirst(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("generationLockUntil")),
                eq(OrgBillingProfile.class));   // lock released
    }

    @Test void beforeBillingStartedOrBillingOffIsRefused() {
        assertThatThrownBy(() -> svc.generate("org1", LocalDate.of(2026, 9, 1), LocalDate.of(2026, 9, 30), Invoice.Origin.MANUAL, pa))
                .hasMessageContaining("starts on 2026-10-15");
        profile.setInvoiceBilling(false);
        assertThatThrownBy(() -> svc.generate("org1", LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), Invoice.Origin.MANUAL, pa))
                .hasMessageContaining("Invoice billing is off");
    }

    @Test void overlappingPeriodIsBlockedAndTheLockReleased() {
        when(mongo.findOne(any(Query.class), eq(Invoice.class))).thenReturn(Invoice.builder().number("INV-2026-0007")
                .periodFrom("2026-11-01").periodTo("2026-11-30").status(Invoice.Status.ISSUED).build());
        assertThatThrownBy(() -> svc.generate("org1", LocalDate.of(2026, 11, 15), LocalDate.of(2026, 11, 20), Invoice.Origin.MANUAL, pa))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("INV-2026-0007").hasMessageContaining("Void it first");
        verify(mongo, never()).insert(any(Invoice.class));
        verify(mongo).updateFirst(any(Query.class), any(UpdateDefinition.class), eq(OrgBillingProfile.class));
    }

    @Test void secondConcurrentGenerationWaits() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), eq(OrgBillingProfile.class))).thenReturn(null);
        assertThatThrownBy(() -> svc.generate("org1", LocalDate.of(2026, 10, 16), LocalDate.of(2026, 10, 31), Invoice.Origin.MANUAL, pa))
                .hasMessageContaining("being generated");
    }

    Invoice draft() {
        return Invoice.builder().id("inv1").orgId("org1").orgName("Acme").status(Invoice.Status.ISSUING).currency("KES")
                .periodFrom("2026-11-01").periodTo("2026-11-30").paymentTermsDays(15).total(new BigDecimal("100"))
                .lines(new ArrayList<>()).taxes(new ArrayList<>()).build();
    }

    @Test void issueAssignsTheYearlyNumberAndDueDate() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class))).thenReturn(draft());
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Document.class), eq("invoice_counters")))
                .thenReturn(new Document("seq", 12L));
        when(mongo.findAndReplace(any(Query.class), any(Invoice.class), any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class)))
                .thenAnswer(i -> i.getArgument(1));
        Invoice inv = svc.issue("inv1", pa);
        int year = LocalDate.now().getYear();
        assertThat(inv.getNumber()).isEqualTo("INV-" + year + "-0012");
        assertThat(inv.getStatus()).isEqualTo(Invoice.Status.ISSUED);
        assertThat(inv.getIssueDate()).isEqualTo(LocalDate.now().toString());
        assertThat(inv.getDueDate()).isEqualTo(LocalDate.now().plusDays(15).toString());
        assertThat(inv.getBillingEmails()).containsExactly("ap@acme.example");
        verify(mongo).findAndModify(argThat((Query q) -> q.toString().contains("INV-" + year)), any(UpdateDefinition.class),
                any(FindAndModifyOptions.class), eq(Document.class), eq("invoice_counters"));
    }

    @Test void failedIssueGoesBackToDraftWithoutANumber() {
        Invoice d = draft();
        d.setTotal(new BigDecimal("-1"));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class))).thenReturn(d);
        assertThatThrownBy(() -> svc.issue("inv1", pa)).hasMessageContaining("negative");
        verify(mongo, never()).findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Document.class), eq("invoice_counters"));
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("ISSUING")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("DRAFT")), eq(Invoice.class));

        when(settings.get()).thenReturn(InvoiceSettings.builder().build());
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class))).thenReturn(draft());
        assertThatThrownBy(() -> svc.issue("inv1", pa)).hasMessageContaining("seller details");
    }

    @Test void onlyDraftsCanBeIssuedOrDeleted() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class))).thenReturn(null);
        when(mongo.findById("inv1", Invoice.class)).thenReturn(Invoice.builder().id("inv1").status(Invoice.Status.ISSUED).build());
        assertThatThrownBy(() -> svc.issue("inv1", pa)).hasMessageContaining("Only draft");
        assertThatThrownBy(() -> svc.deleteDraft("inv1", pa)).hasMessageContaining("Only draft");
        assertThatThrownBy(() -> svc.updateDraft("inv1", null, null, List.of(), pa)).hasMessageContaining("Only draft");
    }

    @Test void manualLinesAreValidated() {
        Invoice.Line l = InvoiceService.manualLine(new InvoiceService.ManualLine(" Setup fee ", new BigDecimal("2"), new BigDecimal("150.5")), "KES");
        assertThat(l.getAmount()).isEqualByComparingTo("301.00");
        assertThat(l.getDescription()).isEqualTo("Setup fee");
        Invoice.Line disc = InvoiceService.manualLine(new InvoiceService.ManualLine("Discount", null, new BigDecimal("-50")), "KES");
        assertThat(disc.getAmount()).isEqualByComparingTo("-50.00");
        assertThatThrownBy(() -> InvoiceService.manualLine(new InvoiceService.ManualLine(" ", BigDecimal.ONE, BigDecimal.ONE), "KES"))
                .hasMessageContaining("description");
        assertThatThrownBy(() -> InvoiceService.manualLine(new InvoiceService.ManualLine("x", BigDecimal.ONE, null), "KES"))
                .hasMessageContaining("Unit price");
    }
}
