package com.braify.feature.invoicing.model;

/** Usage that can be charged on an invoice. Each has a unit price and optional included allowance. */
public enum BillingMetric {
    EMAILS("Emails sent", "email", "emails", "Every email incl. CC copies, e-sign and system emails"),
    ESIGN_DOCS("E-sign documents", "document", "documents", "Documents sent for signature"),
    PDFS("PDFs generated", "PDF", "PDFs", "PDFs generated in the app, by API and in bulk"),
    SMS("SMS sent", "SMS", "SMS", "SMS reminders sent"),
    API_CALLS("API calls", "call", "calls", "External API calls"),
    STORAGE_GB("Storage", "GB", "GB", "Peak storage used in the period"),
    USERS("Active users", "user", "users", "Peak active users in the period");

    public final String label;
    public final String unit;
    public final String unitPlural;
    public final String description;

    BillingMetric(String label, String unit, String unitPlural, String description) {
        this.label = label;
        this.unit = unit;
        this.unitPlural = unitPlural;
        this.description = description;
    }

    /** "1 email", "0 emails", "1.5 GB". */
    public String units(java.math.BigDecimal qty) {
        return qty != null && qty.compareTo(java.math.BigDecimal.ONE) == 0 ? unit : unitPlural;
    }

    /** Peak-style metrics are measured as the highest daily value, not a sum. */
    public boolean isPeak() {
        return this == STORAGE_GB || this == USERS;
    }
}
