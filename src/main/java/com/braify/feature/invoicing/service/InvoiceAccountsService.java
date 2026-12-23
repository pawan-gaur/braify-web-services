package com.braify.feature.invoicing.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Everything after an invoice is issued: payments (partial allowed, never more than the balance),
 * status (ISSUED / PARTIALLY_PAID / PAID / OVERDUE), voiding with a credit note, and which payment
 * reminder is due. Post-issue writes are guarded by {@link Invoice#getRevision()} so two admins
 * can't overwrite each other.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InvoiceAccountsService {

    static final int MAX_PAYMENTS = 100;
    /** Overdue reminders stop after this many weekly reminders. */
    static final int MAX_OVERDUE_REMINDERS = 12;
    /** A missed reminder is still sent up to this many days late (after downtime), never older. */
    static final int REMINDER_GRACE_DAYS = 2;

    private final MongoTemplate mongo;
    private final InvoiceService invoices;
    private final AuditLogService audit;

    // ── Status ───────────────────────────────────────────────────────────────

    /** The status an issued invoice should have, from its balance and due date. */
    public static Invoice.Status statusFor(BigDecimal total, BigDecimal paid, String dueDate, LocalDate today) {
        BigDecimal p = paid != null ? paid : BigDecimal.ZERO;
        if (p.compareTo(total) >= 0) return Invoice.Status.PAID;
        if (dueDate != null && LocalDate.parse(dueDate).isBefore(today)) return Invoice.Status.OVERDUE;
        return p.signum() > 0 ? Invoice.Status.PARTIALLY_PAID : Invoice.Status.ISSUED;
    }

    /** Daily: open invoices past their due date become OVERDUE. @return how many changed */
    public long markOverdue(LocalDate today) {
        return mongo.updateMulti(Query.query(Criteria.where("status").in(Invoice.Status.ISSUED, Invoice.Status.PARTIALLY_PAID)
                        .and("dueDate").lt(today.toString())),
                new Update().set("status", Invoice.Status.OVERDUE).set("updatedAt", LocalDateTime.now()).inc("revision", 1),
                Invoice.class).getModifiedCount();
    }

    // ── Payments ─────────────────────────────────────────────────────────────

    public record PaymentRequest(String date, BigDecimal amount, Invoice.Payment.Method method, String reference, String note) {}

    public Invoice recordPayment(String id, PaymentRequest req, AppUser by) {
        Invoice inv = invoices.get(id);
        if (!inv.getStatus().open()) {
            throw new IllegalStateException(inv.getStatus() == Invoice.Status.PAID ? "This invoice is already paid."
                    : "Payments can only be recorded on issued, unpaid invoices.");
        }
        if (req == null) throw new IllegalArgumentException("Payment details are required");
        if (req.method() == null) throw new IllegalArgumentException("Payment method is required");
        int scale = InvoiceCalculator.scale(inv.getCurrency());
        if (req.amount() == null || req.amount().signum() <= 0) throw new IllegalArgumentException("Amount must be more than zero");
        BigDecimal amount = BillingValidation.amount(req.amount(), scale, "Amount").setScale(scale, RoundingMode.UNNECESSARY);
        if (amount.compareTo(inv.getBalance()) > 0) {
            throw new IllegalArgumentException("That's more than the balance of " + InvoiceCalculator.money(inv.getBalance(), inv.getCurrency()) + ".");
        }
        if (inv.getPayments().size() >= MAX_PAYMENTS) throw new IllegalStateException("Too many payments on one invoice");
        String date = paymentDate(req.date());

        Invoice.Payment p = Invoice.Payment.builder()
                .id(UUID.randomUUID().toString())
                .date(date)
                .amount(amount)
                .method(req.method())
                .reference(BillingValidation.text(req.reference(), 100, "Reference"))
                .note(BillingValidation.text(req.note(), BillingValidation.MAX_NOTE, "Note"))
                .recordedAt(LocalDateTime.now())
                .recordedBy(who(by))
                .build();
        List<Invoice.Payment> payments = new ArrayList<>(inv.getPayments());
        payments.add(p);
        Invoice saved = savePayments(inv, payments, by);
        log(saved, "Payment recorded", Map.of("amount", amount.toPlainString() + " " + inv.getCurrency(), "method", req.method().name(),
                "balance", saved.getBalance().toPlainString()), by);
        return saved;
    }

    /** The gateway took the money, but it can't be put on this invoice. */
    public static class CannotApplyPayment extends RuntimeException {
        CannotApplyPayment(String why) { super(why); }
    }

    /**
     * Records a payment confirmed by the online gateway. Safe to call repeatedly for the same payment,
     * and retried when the invoice changes at the same moment.
     */
    public Invoice recordGatewayPayment(String id, BigDecimal amount, String gatewayPaymentId, Invoice.Payment.Method method, String gateway) {
        for (int attempt = 1; ; attempt++) {
            Invoice inv = invoices.get(id);
            if (inv.getPayments().stream().anyMatch(p -> gatewayPaymentId.equals(p.getGatewayPaymentId()))) return inv;
            if (!inv.getStatus().open()) throw new CannotApplyPayment("the invoice is " + inv.getStatus().name().toLowerCase());
            if (amount.compareTo(inv.getBalance()) > 0) throw new CannotApplyPayment("it is more than the invoice's balance");
            List<Invoice.Payment> payments = new ArrayList<>(inv.getPayments());
            payments.add(Invoice.Payment.builder()
                    .id(UUID.randomUUID().toString()).date(LocalDate.now().toString()).amount(amount).method(method)
                    .reference(gatewayPaymentId).gatewayPaymentId(gatewayPaymentId)
                    .recordedAt(LocalDateTime.now()).recordedBy(gateway)
                    .build());
            Invoice saved;
            try {
                saved = savePayments(inv, payments, null);
            } catch (IllegalStateException e) {   // changed meanwhile: re-read and re-check
                if (attempt >= 5) throw e;
                continue;
            }
            log(saved, "Paid online (" + gateway + ")", Map.of("amount", amount.toPlainString() + " " + inv.getCurrency(),
                    "reference", gatewayPaymentId, "balance", saved.getBalance().toPlainString()), null);
            return saved;
        }
    }

    /** Removes a payment recorded by mistake (not on a void invoice). */
    public Invoice deletePayment(String id, String paymentId, AppUser by) {
        Invoice inv = invoices.get(id);
        if (!inv.getStatus().open() && inv.getStatus() != Invoice.Status.PAID) {
            throw new IllegalStateException("Payments can't be changed on this invoice.");
        }
        Invoice.Payment removed = inv.getPayments().stream().filter(p -> p.getId().equals(paymentId)).findFirst()
                .orElseThrow(() -> new RuntimeException("Payment not found"));
        List<Invoice.Payment> payments = new ArrayList<>(inv.getPayments());
        payments.remove(removed);
        Invoice saved = savePayments(inv, payments, by);
        log(saved, "Payment removed", Map.of("amount", removed.getAmount().toPlainString() + " " + inv.getCurrency(),
                "balance", saved.getBalance().toPlainString()), by);
        return saved;
    }

    private Invoice savePayments(Invoice inv, List<Invoice.Payment> payments, AppUser by) {
        BigDecimal paid = payments.stream().map(Invoice.Payment::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add)
                .setScale(InvoiceCalculator.scale(inv.getCurrency()), RoundingMode.HALF_UP);
        long rev = inv.getRevision();
        inv.setPayments(payments);
        inv.setAmountPaid(paid);
        inv.setBalance(inv.getTotal().subtract(paid));
        inv.setStatus(statusFor(inv.getTotal(), paid, inv.getDueDate(), LocalDate.now()));
        inv.setRevision(rev + 1);
        inv.setUpdatedAt(LocalDateTime.now());
        inv.setUpdatedBy(who(by));
        Invoice saved = mongo.findAndReplace(Query.query(Criteria.where("_id").is(inv.getId()).and("revision").is(rev)
                        .and("status").in(Invoice.Status.ISSUED, Invoice.Status.PARTIALLY_PAID, Invoice.Status.OVERDUE, Invoice.Status.PAID)),
                inv, FindAndReplaceOptions.options().returnNew(), Invoice.class, "invoices", Invoice.class);
        if (saved == null) throw new IllegalStateException("The invoice changed while you were editing it. Reload and try again.");
        return saved;
    }

    static String paymentDate(String s) {
        if (s == null || s.isBlank()) return LocalDate.now().toString();
        try {
            LocalDate d = LocalDate.parse(s.trim());
            if (d.isAfter(LocalDate.now())) throw new IllegalArgumentException("Payment date can't be in the future");
            if (d.isBefore(LocalDate.of(2020, 1, 1))) throw new IllegalArgumentException("Payment date is too far in the past");
            return d.toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Payment date must be yyyy-MM-dd");
        }
    }

    // ── Void + credit note ───────────────────────────────────────────────────

    /**
     * Cancels an issued, unpaid invoice with a full credit note (CN-2026-0001). Its period becomes
     * free to invoice again. Invoices with recorded payments must have them removed first.
     */
    public CreditNote voidWithCreditNote(String id, String reason, AppUser by) {
        String why = BillingValidation.text(reason, BillingValidation.MAX_NOTE, "Reason");
        if (why == null || why.length() < 3) throw new IllegalArgumentException("Give a reason for the credit note");
        Invoice inv = invoices.get(id);
        if (!inv.getStatus().open()) {
            throw new IllegalStateException(inv.getStatus() == Invoice.Status.PAID
                    ? "A paid invoice can't be voided. Remove its payments first if they were recorded by mistake."
                    : "Only issued, unpaid invoices can be voided.");
        }
        if (inv.getAmountPaid() != null && inv.getAmountPaid().signum() > 0) {
            throw new IllegalStateException("This invoice has payments recorded. Remove them first (or record a refund outside Braify).");
        }
        LocalDateTime now = LocalDateTime.now();
        Invoice.Status before = inv.getStatus();
        // 1. Claim: VOID, only if nothing changed meanwhile.
        Invoice claimed = mongo.findAndModify(Query.query(Criteria.where("_id").is(id).and("revision").is(inv.getRevision())
                        .and("status").is(before)),
                new Update().set("status", Invoice.Status.VOID).set("voidedAt", now).set("voidedBy", who(by))
                        .set("voidReason", why).set("updatedAt", now).inc("revision", 1),
                FindAndModifyOptions.options().returnNew(true), Invoice.class);
        if (claimed == null) throw new IllegalStateException("The invoice changed while you were editing it. Reload and try again.");
        try {
            CreditNote cn = mongo.insert(CreditNote.builder()
                    .number(nextNumber(LocalDate.now().getYear()))
                    .orgId(inv.getOrgId()).orgName(inv.getOrgName())
                    .invoiceId(inv.getId()).invoiceNumber(inv.getNumber())
                    .periodFrom(inv.getPeriodFrom()).periodTo(inv.getPeriodTo())
                    .currency(inv.getCurrency()).subtotal(inv.getSubtotal()).taxes(inv.getTaxes()).total(inv.getTotal())
                    .reason(why).issueDate(LocalDate.now().toString())
                    .billTo(inv.getBillTo()).billingEmails(inv.getBillingEmails())
                    .seller(inv.getSeller()).sellerEmail(inv.getSellerEmail()).sellerPhone(inv.getSellerPhone())
                    .sellerWebsite(inv.getSellerWebsite()).footerNote(inv.getFooterNote())
                    .sellerLogoFileId(inv.getSellerLogoFileId()).brandColor(inv.getBrandColor())
                    .createdAt(now).createdBy(who(by))
                    .build());
            mongo.updateFirst(Query.query(Criteria.where("_id").is(id)),
                    new Update().set("creditNoteId", cn.getId()).set("creditNoteNumber", cn.getNumber()), Invoice.class);
            log(claimed, "Voided with credit note " + cn.getNumber(), Map.of("reason", why), by);
            return cn;
        } catch (RuntimeException e) {
            // Undo the void so the invoice isn't left cancelled without a credit note.
            mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("status").is(Invoice.Status.VOID).and("creditNoteId").is(null)),
                    new Update().set("status", before).unset("voidedAt").unset("voidedBy").unset("voidReason").inc("revision", 1),
                    Invoice.class);
            if (e instanceof DuplicateKeyException) throw new IllegalStateException("This invoice already has a credit note.");
            throw e;
        }
    }

    String nextNumber(int year) {
        String key = "CN-" + year;
        Document c = mongo.findAndModify(Query.query(Criteria.where("_id").is(key)), new Update().inc("seq", 1L),
                FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, "invoice_counters");
        long seq = c != null && c.get("seq") instanceof Number n ? n.longValue() : 1L;
        return key + "-" + String.format("%04d", seq);
    }

    public CreditNote creditNote(String id) {
        CreditNote cn = mongo.findById(id, CreditNote.class);
        if (cn == null) throw new RuntimeException("Credit note not found");
        return cn;
    }

    public List<CreditNote> creditNotes(String orgId) {
        Query q = orgId == null ? new Query() : Query.query(Criteria.where("orgId").is(orgId));
        return mongo.find(q.with(Sort.by(Sort.Direction.DESC, "createdAt")).limit(500), CreditNote.class);
    }

    public void recordCreditNoteEmail(String id, String error) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)),
                error == null ? new Update().set("emailedAt", LocalDateTime.now()).unset("emailError")
                              : new Update().set("emailError", error), CreditNote.class);
    }

    // ── Reminders ────────────────────────────────────────────────────────────

    public Invoice setRemindersPaused(String id, boolean paused, AppUser by) {
        Invoice saved = mongo.findAndModify(Query.query(Criteria.where("_id").is(id)),
                new Update().set("remindersPaused", paused).set("updatedAt", LocalDateTime.now()).set("updatedBy", who(by)),
                FindAndModifyOptions.options().returnNew(true), Invoice.class);
        if (saved == null) throw new RuntimeException("Invoice not found");
        return saved;
    }

    /**
     * The reminder to send today, if any: 3 days before the due date (D-3), on it (D0), then weekly
     * while overdue (D+7 … D+84). Milestones on or before the issue date are skipped; one missed by
     * downtime is still sent up to {@link #REMINDER_GRACE_DAYS} days late; each is sent once.
     */
    public static Optional<String> reminderDue(Invoice inv, LocalDate today) {
        if (!inv.getStatus().open() || inv.isRemindersPaused() || inv.getDueDate() == null) return Optional.empty();
        if (inv.getBalance() == null || inv.getBalance().signum() <= 0) return Optional.empty();
        if (inv.getBillingEmails() == null || inv.getBillingEmails().isEmpty()) return Optional.empty();
        LocalDate due = LocalDate.parse(inv.getDueDate());
        LocalDate issued = inv.getIssueDate() != null ? LocalDate.parse(inv.getIssueDate()) : null;

        String key = null;
        LocalDate when = null;
        // Latest milestone on or before today.
        long overdueDays = ChronoUnit.DAYS.between(due, today);
        if (overdueDays >= 7) {
            long weeks = Math.min(overdueDays / 7, MAX_OVERDUE_REMINDERS);
            key = "D+" + (weeks * 7);
            when = due.plusDays(weeks * 7);
        } else if (!today.isBefore(due)) {
            key = "D0";
            when = due;
        } else if (!today.isBefore(due.minusDays(3))) {
            key = "D-3";
            when = due.minusDays(3);
        }
        if (key == null) return Optional.empty();
        if (issued != null && !when.isAfter(issued)) return Optional.empty();
        if (ChronoUnit.DAYS.between(when, today) > REMINDER_GRACE_DAYS) return Optional.empty();
        String k = key;
        boolean sent = inv.getReminders() != null && inv.getReminders().stream().anyMatch(r -> k.equals(r.getKey()));
        return sent ? Optional.empty() : Optional.of(key);
    }

    /** Records a reminder (claims the key first so two nodes never both send it). @return true if this caller claimed it */
    public boolean claimReminder(String id, String key) {
        return mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("reminders.key").ne(key)),
                new Update().push("reminders", Invoice.Reminder.builder().key(key).sentAt(LocalDateTime.now()).build()),
                Invoice.class).getModifiedCount() > 0;
    }

    public void recordReminderError(String id, String key, String error) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("reminders.key").is(key)),
                new Update().set("reminders.$.error", error), Invoice.class);
    }

    // ── Summary ──────────────────────────────────────────────────────────────

    /** Outstanding and overdue balance per currency, plus how many drafts await review. */
    public Map<String, Object> summary() {
        Map<String, Map<String, BigDecimal>> byCurrency = new java.util.TreeMap<>();
        Query q = Query.query(Criteria.where("status").in(Invoice.Status.ISSUED, Invoice.Status.PARTIALLY_PAID, Invoice.Status.OVERDUE));
        q.fields().include("currency", "balance", "status");
        for (Invoice i : mongo.find(q, Invoice.class)) {
            if (i.getBalance() == null) continue;
            Map<String, BigDecimal> m = byCurrency.computeIfAbsent(i.getCurrency(), c -> new java.util.HashMap<>(Map.of(
                    "outstanding", BigDecimal.ZERO, "overdue", BigDecimal.ZERO)));
            m.merge("outstanding", i.getBalance(), BigDecimal::add);
            if (i.getStatus() == Invoice.Status.OVERDUE) m.merge("overdue", i.getBalance(), BigDecimal::add);
        }
        long drafts = mongo.count(Query.query(Criteria.where("status").is(Invoice.Status.DRAFT)), Invoice.class);
        long overdue = mongo.count(Query.query(Criteria.where("status").is(Invoice.Status.OVERDUE)), Invoice.class);
        return Map.of("byCurrency", byCurrency, "drafts", drafts, "overdueCount", overdue);
    }

    private static String who(AppUser by) {
        return by != null ? by.getEmail() : InvoiceService.SYSTEM;
    }

    private void log(Invoice inv, String what, Map<String, Object> changes, AppUser by) {
        try {
            audit.log(inv.getId(), inv.getNumber() + " — " + inv.getOrgName() + ": " + what, AuditLog.Action.UPDATED,
                    AuditLog.ResourceType.ORGANIZATION, 0, changes, who(by), inv.getOrgId());
        } catch (Exception ignored) { /* auditing never blocks billing */ }
    }
}
