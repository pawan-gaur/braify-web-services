package com.braify.feature.invoicing.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/** Platform-wide invoicing settings (singleton): Braify's seller details printed on every invoice. */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "invoice_settings")
public class InvoiceSettings {

    public static final String SINGLETON_ID = "invoicing";

    @Id
    private String id;

    @Builder.Default
    private OrgBillingProfile.BillTo seller = new OrgBillingProfile.BillTo();
    private String sellerEmail;
    private String sellerPhone;
    private String sellerWebsite;
    /** Bank / payment details shown on the invoice (multi-line). */
    private String paymentInstructions;
    /** Small print at the bottom of every invoice. */
    private String footerNote;
    /** Logo printed on invoices (StoredFile id, BRANDING_LOGO; PNG / JPEG / GIF). */
    private String logoFileId;
    /** Accent colour of the invoice design (#RRGGBB). */
    private String brandColor;
    /** Standard notes on every invoice, one per line (printed as bullets under "Notes"). */
    private String invoiceNotes;

    private LocalDateTime updatedAt;
    private String updatedBy;
}
