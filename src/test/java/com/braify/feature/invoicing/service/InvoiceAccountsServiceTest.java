package com.braify.feature.invoicing.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.Invoice.Status;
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

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InvoiceAccountsServiceTest {

    MongoTemplate mongo;
    InvoiceService invoices;
    InvoiceAccountsService svc;
    AppUser pa = AppUser.builder().id("pa").email("pa@x.com").build();
    static final LocalDate TODAY = LocalDate.of(2026, 12, 20);

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        invoices = mock(InvoiceService.class);
        svc = new InvoiceAccountsService(mongo, invoices, mock(AuditLogService.class));
        when(mongo.findAndReplace(any(Query.class), any(Invoice.class), any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class)))
                .thenAnswer(i -> i.getArgument(1));
    }

    static Invoice issued(String total, String paid, String due) {
        return Invoice.builder().id("inv1").number("INV-2026-0001").orgId("org1").orgName("Acme").currency("KES")
                .status(Status.ISSUED).total(new BigDecimal(total)).amountPaid(new BigDecimal(paid))
                .balance(new BigDecimal(total).subtract(new BigDecimal(paid))).issueDate("2026-12-01").dueDate(due)
                .billingEmails(List.of("ap@acme.example")).payments(new ArrayList<>()).reminders(new ArrayList<>()).revision(3).build();
    }

    @Test void statusFromBalanceAndDueDate() {
        BigDecimal t = new BigDecimal("100.00");
        assertThat(InvoiceAccountsService.statusFor(t, BigDecimal.ZERO, "2026-12-31", TODAY)).isEqualTo(Status.ISSUED);
        assertThat(InvoiceAccountsService.statusFor(t, new BigDecimal("40"), "2026-12-31", TODAY)).isEqualTo(Status.PARTIALLY_PAID);
        assertThat(InvoiceAccountsService.statusFor(t, new BigDecimal("40"), "2026-12-19", TODAY)).isEqualTo(Status.OVERDUE);
        assertThat(InvoiceAccountsService.statusFor(t, new BigDecimal("100"), "2026-12-19", TODAY)).isEqualTo(Status.PAID);
        assertThat(InvoiceAccountsService.statusFor(t, BigDecimal.ZERO, "2026-12-20", TODAY)).isEqualTo(Status.ISSUED);   // due today ≠ overdue
    }

    @Test void partialThenFullPayment() {
        Invoice inv = issued("1000.00", "0.00", LocalDate.now().plusDays(10).toString());
        when(invoices.get("inv1")).thenReturn(inv);
        Invoice after = svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, new BigDecimal("400"),
                Invoice.Payment.Method.BANK_TRANSFER, " TX-1 ", null), pa);
        assertThat(after.getStatus()).isEqualTo(Status.PARTIALLY_PAID);
        assertThat(after.getAmountPaid()).isEqualByComparingTo("400.00");
        assertThat(after.getBalance()).isEqualByComparingTo("600.00");
        assertThat(after.getPayments()).singleElement().satisfies(p -> {
            assertThat(p.getReference()).isEqualTo("TX-1");
            assertThat(p.getDate()).isEqualTo(LocalDate.now().toString());
        });
        assertThat(after.getRevision()).isEqualTo(4);
        verify(mongo).findAndReplace(argThat((Query q) -> q.toString().contains("\"revision\" : 3")), any(Invoice.class),
                any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class));

        when(invoices.get("inv1")).thenReturn(after);
        Invoice paid = svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, new BigDecimal("600"),
                Invoice.Payment.Method.MOBILE_MONEY, null, null), pa);
        assertThat(paid.getStatus()).isEqualTo(Status.PAID);
        assertThat(paid.getBalance()).isEqualByComparingTo("0");
    }

    @Test void paymentValidation() {
        Invoice inv = issued("1000.00", "0.00", "2026-12-31");
        when(invoices.get("inv1")).thenReturn(inv);
        var m = Invoice.Payment.Method.CASH;
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, new BigDecimal("1000.01"), m, null, null), pa))
                .hasMessageContaining("more than the balance");
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, BigDecimal.ZERO, m, null, null), pa))
                .hasMessageContaining("more than zero");
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, new BigDecimal("1.001"), m, null, null), pa))
                .hasMessageContaining("2 decimals");
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, BigDecimal.TEN, null, null, null), pa))
                .hasMessageContaining("method");
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(LocalDate.now().plusDays(1).toString(), BigDecimal.TEN, m, null, null), pa))
                .hasMessageContaining("future");
        inv.setStatus(Status.DRAFT);
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, BigDecimal.TEN, m, null, null), pa))
                .hasMessageContaining("issued, unpaid");
    }

    @Test void concurrentChangeIsAConflict() {
        when(invoices.get("inv1")).thenReturn(issued("100.00", "0.00", "2026-12-31"));
        when(mongo.findAndReplace(any(Query.class), any(Invoice.class), any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class)))
                .thenReturn(null);
        assertThatThrownBy(() -> svc.recordPayment("inv1", new InvoiceAccountsService.PaymentRequest(null, BigDecimal.TEN, Invoice.Payment.Method.CASH, null, null), pa))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("changed");
    }

    @Test void removingAPaymentReopensAPaidInvoice() {
        Invoice inv = issued("100.00", "100.00", "2026-11-01");
        inv.setStatus(Status.PAID);
        inv.getPayments().add(Invoice.Payment.builder().id("p1").amount(new BigDecimal("100.00")).build());
        when(invoices.get("inv1")).thenReturn(inv);
        Invoice after = svc.deletePayment("inv1", "p1", pa);
        assertThat(after.getStatus()).isEqualTo(Status.OVERDUE);   // due 1 Nov has passed
        assertThat(after.getBalance()).isEqualByComparingTo("100.00");
        assertThatThrownBy(() -> svc.deletePayment("inv1", "nope", pa)).hasMessageContaining("not found");
    }

    @Test void voidCreatesANumberedCreditNote() {
        when(invoices.get("inv1")).thenReturn(issued("1160.00", "0.00", "2026-12-31"));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class)))
                .thenReturn(issued("1160.00", "0.00", "2026-12-31"));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Document.class), eq("invoice_counters")))
                .thenReturn(new Document("seq", 2L));
        when(mongo.insert(any(CreditNote.class))).thenAnswer(i -> { CreditNote c = i.getArgument(0); c.setId("cn1"); return c; });
        CreditNote cn = svc.voidWithCreditNote("inv1", "Wrong price list", pa);
        assertThat(cn.getNumber()).isEqualTo("CN-" + LocalDate.now().getYear() + "-0002");
        assertThat(cn.getInvoiceNumber()).isEqualTo("INV-2026-0001");
        assertThat(cn.getTotal()).isEqualByComparingTo("1160.00");
        verify(mongo).findAndModify(argThat((Query q) -> q.toString().contains("\"revision\" : 3")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("VOID")), any(FindAndModifyOptions.class), eq(Invoice.class));
    }

    @Test void voidRules() {
        Invoice paidSome = issued("100.00", "10.00", "2026-12-31");
        paidSome.setStatus(Status.PARTIALLY_PAID);
        when(invoices.get("inv1")).thenReturn(paidSome);
        assertThatThrownBy(() -> svc.voidWithCreditNote("inv1", "Duplicate", pa)).hasMessageContaining("payments recorded");
        Invoice paid = issued("100.00", "100.00", "2026-12-31");
        paid.setStatus(Status.PAID);
        when(invoices.get("inv1")).thenReturn(paid);
        assertThatThrownBy(() -> svc.voidWithCreditNote("inv1", "Duplicate", pa)).hasMessageContaining("paid invoice");
        assertThatThrownBy(() -> svc.voidWithCreditNote("inv1", " ", pa)).hasMessageContaining("reason");
    }

    @Test void failedCreditNoteUndoesTheVoid() {
        when(invoices.get("inv1")).thenReturn(issued("100.00", "0.00", "2026-12-31"));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Invoice.class)))
                .thenReturn(issued("100.00", "0.00", "2026-12-31"));
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(Document.class), eq("invoice_counters")))
                .thenReturn(new Document("seq", 1L));
        when(mongo.insert(any(CreditNote.class))).thenThrow(new RuntimeException("db down"));
        assertThatThrownBy(() -> svc.voidWithCreditNote("inv1", "Wrong", pa)).hasMessageContaining("db down");
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("VOID")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("ISSUED")), eq(Invoice.class));
    }

    // ── Reminders ──

    static Invoice open(String due) {
        Invoice i = issued("100.00", "0.00", due);
        i.setIssueDate("2026-11-01");
        return i;
    }

    @Test void reminderSchedule() {
        Invoice i = open("2026-12-20");
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 16))).isEmpty();
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 17))).contains("D-3");
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 20))).contains("D0");
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 24))).isEmpty();   // between milestones, D0 too old
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 27))).contains("D+7");
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2027, 1, 3))).contains("D+14");
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 21))).contains("D0");   // a day late after downtime
    }

    @Test void remindersAreSentOnceAndRespectPauseBalanceAndIssueDate() {
        Invoice i = open("2026-12-20");
        i.getReminders().add(Invoice.Reminder.builder().key("D0").build());
        assertThat(InvoiceAccountsService.reminderDue(i, LocalDate.of(2026, 12, 20))).isEmpty();
        Invoice paused = open("2026-12-20");
        paused.setRemindersPaused(true);
        assertThat(InvoiceAccountsService.reminderDue(paused, LocalDate.of(2026, 12, 20))).isEmpty();
        Invoice paid = open("2026-12-20");
        paid.setStatus(Status.PAID);
        assertThat(InvoiceAccountsService.reminderDue(paid, LocalDate.of(2026, 12, 20))).isEmpty();
        // Due on receipt: the due date is the issue date — no reminder that same day.
        Invoice net0 = open("2026-12-01");
        net0.setIssueDate("2026-12-01");
        assertThat(InvoiceAccountsService.reminderDue(net0, LocalDate.of(2026, 12, 1))).isEmpty();
        assertThat(InvoiceAccountsService.reminderDue(net0, LocalDate.of(2026, 12, 8))).contains("D+7");
        // Weekly overdue reminders stop after 12 weeks.
        Invoice old = open("2026-01-01");
        old.setIssueDate("2025-12-01");
        assertThat(InvoiceAccountsService.reminderDue(old, LocalDate.of(2026, 3, 26))).contains("D+84");
        assertThat(InvoiceAccountsService.reminderDue(old, LocalDate.of(2026, 4, 2))).isEmpty();
    }

    @Test void claimingAReminderIsConditional() {
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(Invoice.class)))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(1, 1L, null));
        assertThat(svc.claimReminder("inv1", "D0")).isTrue();
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("\"reminders.key\" : { \"$ne\" : \"D0\"}")),
                any(UpdateDefinition.class), eq(Invoice.class));
    }
}
