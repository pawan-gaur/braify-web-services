package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.Invoice;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class InvoiceDuesJobTest {

    @Test void marksOverdueThenSendsDueRemindersOnce() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        InvoiceAccountsService accounts = mock(InvoiceAccountsService.class);
        InvoicePdfRenderer pdf = mock(InvoicePdfRenderer.class);
        InvoiceMailer mailer = mock(InvoiceMailer.class);
        InvoiceDuesJob job = new InvoiceDuesJob(mongo, accounts, pdf, mailer, null, null);
        LocalDate today = LocalDate.of(2026, 12, 20);
        Invoice due = Invoice.builder().id("a").number("INV-1").status(Invoice.Status.ISSUED).issueDate("2026-11-20").dueDate("2026-12-20")
                .balance(BigDecimal.TEN).billingEmails(List.of("x@y.z")).reminders(new ArrayList<>()).build();
        Invoice notYet = Invoice.builder().id("b").number("INV-2").status(Invoice.Status.ISSUED).issueDate("2026-12-01").dueDate("2026-12-31")
                .balance(BigDecimal.TEN).billingEmails(List.of("x@y.z")).reminders(new ArrayList<>()).build();
        Invoice raced = Invoice.builder().id("c").number("INV-3").status(Invoice.Status.ISSUED).issueDate("2026-11-20").dueDate("2026-12-20")
                .balance(BigDecimal.TEN).billingEmails(List.of("x@y.z")).reminders(new ArrayList<>()).build();
        when(mongo.find(any(Query.class), eq(Invoice.class))).thenReturn(List.of(due, notYet, raced));
        when(accounts.claimReminder("a", "D0")).thenReturn(true);
        when(accounts.claimReminder("c", "D0")).thenReturn(false);   // another node already sent it
        when(mailer.sendReminder(any(), any(), anyString())).thenReturn(null);

        assertThat(job.runOnce(today)).isEqualTo(1);
        verify(accounts).markOverdue(today);
        verify(mailer).sendReminder(eq(due), any(), eq("D0"));
        verify(mailer, never()).sendReminder(eq(notYet), any(), anyString());
        verify(mailer, never()).sendReminder(eq(raced), any(), anyString());
    }
}
