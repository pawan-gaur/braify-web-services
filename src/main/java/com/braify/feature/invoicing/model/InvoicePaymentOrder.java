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

/** One online payment attempt for an invoice: links the gateway's order to the invoice and its amount. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "invoice_payment_orders")
// At most one order per invoice is offered for payment at a time.
@CompoundIndex(name = "uq_invoice_open_order", def = "{'invoiceId': 1}", unique = true, partialFilter = "{'status': 'CREATED'}")
@CompoundIndex(name = "idx_status_created", def = "{'status': 1, 'createdAt': 1}")
public class InvoicePaymentOrder {

    public enum Status {
        /** Waiting for the customer to pay. */
        CREATED,
        /** Replaced because the invoice balance changed; money can still arrive on it from an open tab. */
        SUPERSEDED,
        /** Paid and recorded on the invoice. */
        PAID,
        /** Money was received but couldn't be put on the invoice (e.g. it was voided): a person must act. */
        NEEDS_REVIEW;

        public boolean pending() { return this == CREATED || this == SUPERSEDED; }
    }

    @Id
    private String id;
    private String orgId;
    private String invoiceId;
    private String invoiceNumber;
    private Status status;

    @Indexed(unique = true)
    private String gatewayOrderId;
    private String gatewayPaymentId;

    private BigDecimal amount;
    /** {@link #amount} in the currency's smallest unit, as sent to the gateway. */
    private long amountMinor;
    private String currency;

    private String reviewReason;
    private LocalDateTime createdAt;
    private String createdBy;
    private LocalDateTime settledAt;
}
