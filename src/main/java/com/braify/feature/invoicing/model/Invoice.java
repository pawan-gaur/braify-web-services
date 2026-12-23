package com.braify.feature.invoicing.model;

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
import java.util.ArrayList;
import java.util.List;

/**
 * An invoice Braify issues to an organisation for one period (inclusive UTC days).
 * DRAFT invoices can be recalculated and edited and have no number; issuing assigns a gap-free
 * number (INV-2026-0001), snapshots the seller / bill-to details and locks the content.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "invoices")
@CompoundIndex(name = "idx_org_period", def = "{'orgId': 1, 'periodFrom': 1, 'periodTo': 1}")
@CompoundIndex(name = "idx_status_issued", def = "{'status': 1, 'issueDate': -1}")
public class Invoice {

    /**
     * DRAFT → ISSUING (short claim) → ISSUED; then PARTIALLY_PAID / PAID as payments are recorded,
     * OVERDUE once past the due date with a balance, or VOID (cancelled by a credit note).
     */
    public enum Status {
        DRAFT, ISSUING, ISSUED, PARTIALLY_PAID, PAID, OVERDUE, VOID;

        /** Issued and still collectable. */
        public boolean open() { return this == ISSUED || this == PARTIALLY_PAID || this == OVERDUE; }
        /** Visible to the organisation's Org Admins. */
        public boolean issued() { return open() || this == PAID || this == VOID; }
    }
    public enum Origin { AUTOMATIC, MANUAL }

    @Id
    private String id;
    @Indexed(unique = true, sparse = true)
    private String number;

    private String orgId;
    private String orgName;
    private Status status;
    private Origin origin;

    /** yyyy-MM-dd, inclusive. */
    private String periodFrom;
    private String periodTo;

    private String currency;
    @Builder.Default
    private List<Line> lines = new ArrayList<>();
    private BigDecimal subtotal;
    @Builder.Default
    private List<TaxLine> taxes = new ArrayList<>();
    private BigDecimal taxTotal;
    private BigDecimal total;

    /** Printed on the invoice (from the org's billing settings, editable on a draft). */
    private String note;
    /** Platform Admins only. */
    private String internalNote;

    /** Which prices were used ("ORG" or "PLAN_DEFAULT") and a copy of them. */
    private String rateCardSource;
    private RateCard rateCard;

    // Snapshots (refreshed on recalculation; frozen at issue).
    private OrgBillingProfile.BillTo billTo;
    private List<String> billingEmails;
    private int paymentTermsDays;
    private OrgBillingProfile.BillTo seller;
    private String sellerEmail;
    private String sellerPhone;
    private String sellerWebsite;
    private String paymentInstructions;
    private String footerNote;
    private String sellerLogoFileId;
    private String brandColor;
    /** Standard notes from the seller settings (bullets). */
    private List<String> standardNotes;

    /** yyyy-MM-dd. */
    private String issueDate;
    private String dueDate;

    private LocalDateTime calculatedAt;
    private LocalDateTime createdAt;
    private String createdBy;
    private LocalDateTime updatedAt;
    private String updatedBy;
    private LocalDateTime issuedAt;
    private String issuedBy;

    private LocalDateTime emailedAt;
    private String emailError;

    // ── After issue ──
    @Builder.Default
    private List<Payment> payments = new ArrayList<>();
    private BigDecimal amountPaid;
    private BigDecimal balance;
    @Builder.Default
    private List<Reminder> reminders = new ArrayList<>();
    /** Platform Admin can stop automatic reminders for this invoice. */
    private boolean remindersPaused;
    private LocalDateTime voidedAt;
    private String voidedBy;
    private String voidReason;
    private String creditNoteId;
    private String creditNoteNumber;
    /** Optimistic-concurrency counter for post-issue changes (payments, void). */
    private long revision;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Payment {
        public enum Method { BANK_TRANSFER, MOBILE_MONEY, CARD, CHEQUE, CASH, OTHER }
        private String id;
        /** yyyy-MM-dd. */
        private String date;
        private BigDecimal amount;
        private Method method;
        private String reference;
        /** Set when the payment came from the online gateway (never typed in by hand). */
        private String gatewayPaymentId;
        private String note;
        private LocalDateTime recordedAt;
        private String recordedBy;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Reminder {
        /** D-3, D0, D+7, D+14, … */
        private String key;
        private LocalDateTime sentAt;
        private String error;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Line {
        public enum Type { FEE, USAGE, MANUAL }
        private String id;
        private Type type;
        /** USAGE only. */
        private BillingMetric metric;
        private String description;
        /** Measured / entered quantity. */
        private BigDecimal quantity;
        /** Allowance deducted (USAGE). */
        private BigDecimal included;
        /** Quantity charged. */
        private BigDecimal billable;
        private String unit;
        private BigDecimal unitPrice;
        private BigDecimal amount;
        private boolean estimated;
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TaxLine {
        private String name;
        private BigDecimal ratePercent;
        private BigDecimal amount;
    }
}
