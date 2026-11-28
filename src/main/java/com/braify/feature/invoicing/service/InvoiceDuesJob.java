package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDate;
import java.util.Optional;

/**
 * Daily at 03:00 UTC: marks unpaid invoices past their due date OVERDUE, then emails the payment
 * reminders that are due (3 days before, on the due date, weekly while overdue). Each reminder is
 * claimed in the database before sending, so it goes out once even with several servers.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InvoiceDuesJob {

    private final MongoTemplate mongo;
    private final InvoiceAccountsService accounts;
    private final InvoicePdfRenderer pdf;
    private final InvoiceMailer mailer;
    private final SchedulerLock schedulerLock;
    private final ErrorReporter errorReporter;

    @Scheduled(cron = "0 0 3 * * *", zone = "UTC")
    public void run() {
        schedulerLock.runLocked("invoice-dues", Duration.ofHours(6), () -> {
            try {
                runOnce(LocalDate.now());
            } catch (Exception e) {
                log.error("Invoice dues run failed: {}", e.getMessage(), e);
                errorReporter.reportJob("Invoice dues and reminders", e);
            }
        });
    }

    /** @return reminders sent */
    int runOnce(LocalDate today) {
        long overdue = accounts.markOverdue(today);
        if (overdue > 0) log.info("{} invoice(s) became overdue", overdue);
        int sent = 0;
        Query open = Query.query(Criteria.where("status").in(Invoice.Status.ISSUED, Invoice.Status.PARTIALLY_PAID, Invoice.Status.OVERDUE)
                .and("remindersPaused").ne(true));
        for (Invoice inv : mongo.find(open, Invoice.class)) {
            Optional<String> key = InvoiceAccountsService.reminderDue(inv, today);
            if (key.isEmpty() || !accounts.claimReminder(inv.getId(), key.get())) continue;
            try {
                String error = mailer.sendReminder(inv, pdf.render(inv), key.get());
                if (error != null) accounts.recordReminderError(inv.getId(), key.get(), error);
                sent++;
            } catch (Exception e) {
                log.warn("Reminder {} for invoice {} failed: {}", key.get(), inv.getNumber(), e.getMessage());
                accounts.recordReminderError(inv.getId(), key.get(), e.getMessage());
            }
        }
        if (sent > 0) log.info("Sent {} invoice payment reminder(s)", sent);
        return sent;
    }
}
