package com.braify.feature.invoicing.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * How Braify invoices one organisation (manual invoice billing). The document id is the org id.
 * A Platform Admin sets everything; the org's Org Admins may edit {@link #billTo} and
 * {@link #billingEmails} only.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "org_billing_profiles")
public class OrgBillingProfile {

    @Id
    private String orgId;

    /** Monthly invoices are generated only while this is on. */
    private boolean invoiceBilling;
    /** First day billed (yyyy-MM-dd, UTC); set when invoice billing is first turned on. */
    private String billingStartDate;

    /** ISO 4217. */
    private String currency;
    /** Up to two taxes added on top of the subtotal. */
    @Builder.Default
    private List<Tax> taxes = new ArrayList<>();
    /** Net days until an issued invoice is due. */
    @Builder.Default
    private int paymentTermsDays = 30;

    @Builder.Default
    private BillTo billTo = new BillTo();
    /** Invoices, reminders and credit notes go to these addresses. */
    @Builder.Default
    private List<String> billingEmails = new ArrayList<>();
    /** Printed on every invoice (e.g. PO number, contract reference). */
    private String invoiceNote;

    /** Last month (yyyy-MM) the automatic run handled, so it runs once per month even after downtime. */
    private String lastAutoRunMonth;
    /** Short lock while an invoice is generated, so two requests can't both pass the overlap check. */
    private LocalDateTime generationLockUntil;

    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private String updatedBy;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Tax {
        private String name;
        /** Percent, e.g. 16 or 9.5. */
        private BigDecimal ratePercent;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BillTo {
        private String legalName;
        private String addressLine1;
        private String addressLine2;
        private String city;
        private String state;
        private String postalCode;
        private String country;
        private String taxId;
    }
}
