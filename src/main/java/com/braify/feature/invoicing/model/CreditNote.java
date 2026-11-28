package com.braify.feature.invoicing.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Cancels an issued invoice in full (CN-2026-0001). The invoice becomes VOID and its period can be
 * invoiced again. Amounts are the invoice's, shown as credits.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "credit_notes")
public class CreditNote {
    @Id
    private String id;
    @Indexed(unique = true)
    private String number;
    @Indexed
    private String orgId;
    private String orgName;
    @Indexed(unique = true)
    private String invoiceId;
    private String invoiceNumber;
    private String periodFrom;
    private String periodTo;
    private String currency;
    private BigDecimal subtotal;
    @Builder.Default
    private List<Invoice.TaxLine> taxes = new ArrayList<>();
    private BigDecimal total;
    private String reason;
    /** yyyy-MM-dd. */
    private String issueDate;

    private OrgBillingProfile.BillTo billTo;
    private List<String> billingEmails;
    private OrgBillingProfile.BillTo seller;
    private String sellerEmail;
    private String sellerPhone;
    private String sellerWebsite;
    private String footerNote;
    private String sellerLogoFileId;
    private String brandColor;

    private LocalDateTime createdAt;
    private String createdBy;
    private LocalDateTime emailedAt;
    private String emailError;
}
