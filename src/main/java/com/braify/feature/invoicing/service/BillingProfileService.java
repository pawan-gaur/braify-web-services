package com.braify.feature.invoicing.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Per-organisation invoice billing settings. */
@Service
@RequiredArgsConstructor
public class BillingProfileService {

    private final MongoTemplate mongo;
    private final RateCardService rateCards;
    private final AuditLogService audit;

    /** Saved profile, or an empty (unsaved) one with defaults. */
    public OrgBillingProfile get(String orgId) {
        requireOrg(orgId);
        OrgBillingProfile p = mongo.findById(orgId, OrgBillingProfile.class);
        return p != null ? p : OrgBillingProfile.builder().orgId(orgId).build();
    }

    /** Organisations Braify invoices: id, name, currency, start date. */
    public List<Map<String, Object>> invoiced() {
        List<Map<String, Object>> out = new java.util.ArrayList<>();
        for (OrgBillingProfile p : mongo.find(org.springframework.data.mongodb.core.query.Query.query(
                org.springframework.data.mongodb.core.query.Criteria.where("invoiceBilling").is(true)), OrgBillingProfile.class)) {
            Organization org = mongo.findById(p.getOrgId(), Organization.class);
            if (org == null || org.isDeleted()) continue;
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("orgId", p.getOrgId());
            o.put("name", org.getName());
            o.put("currency", p.getCurrency());
            o.put("billingStartDate", p.getBillingStartDate());
            out.add(o);
        }
        out.sort(java.util.Comparator.comparing(m -> String.valueOf(m.get("name")).toLowerCase()));
        return out;
    }

    /** Platform Admin: everything. */
    public OrgBillingProfile saveByPlatformAdmin(String orgId, OrgBillingProfile in, AppUser by) {
        Organization org = requireOrg(orgId);
        OrgBillingProfile current = mongo.findById(orgId, OrgBillingProfile.class);
        boolean created = current == null;
        OrgBillingProfile p = created ? OrgBillingProfile.builder().orgId(orgId).createdAt(LocalDateTime.now()).build() : current;

        String currency = in.getCurrency() == null || in.getCurrency().isBlank() ? null : BillingValidation.currency(in.getCurrency());
        // The org's own prices are in one currency; changing the billing currency would leave them unusable.
        RateCard own = rateCards.orgCard(orgId).orElse(null);
        if (own != null && currency != null && !currency.equals(own.getCurrency())) {
            throw new IllegalArgumentException("This organisation's own prices are in " + own.getCurrency()
                    + ". Change or remove them before switching the billing currency to " + currency + ".");
        }
        p.setCurrency(currency);
        p.setTaxes(BillingValidation.taxes(in.getTaxes()));
        p.setPaymentTermsDays(BillingValidation.paymentTerms(in.getPaymentTermsDays()));
        p.setBillTo(BillingValidation.billTo(in.getBillTo()));
        p.setBillingEmails(BillingValidation.emails(in.getBillingEmails()));
        p.setInvoiceNote(BillingValidation.text(in.getInvoiceNote(), BillingValidation.MAX_NOTE, "Invoice note"));

        if (in.isInvoiceBilling()) {
            assertCanInvoice(org, p);
            String start = in.getBillingStartDate() != null && !in.getBillingStartDate().isBlank()
                    ? startDate(in.getBillingStartDate())
                    : (p.getBillingStartDate() != null ? p.getBillingStartDate() : LocalDate.now().toString());
            p.setBillingStartDate(start);
        }
        p.setInvoiceBilling(in.isInvoiceBilling());
        stamp(p, by);
        p = mongo.save(p);
        log(org, created ? AuditLog.Action.CREATED : AuditLog.Action.UPDATED, p, by);
        return p;
    }

    /** Org Admin: only the bill-to details and billing emails of their own org. */
    public OrgBillingProfile saveByOrgAdmin(String orgId, OrgBillingProfile.BillTo billTo, List<String> billingEmails, AppUser by) {
        Organization org = requireOrg(orgId);
        OrgBillingProfile p = mongo.findById(orgId, OrgBillingProfile.class);
        if (p == null) p = OrgBillingProfile.builder().orgId(orgId).createdAt(LocalDateTime.now()).build();
        OrgBillingProfile.BillTo b = BillingValidation.billTo(billTo);
        List<String> emails = BillingValidation.emails(billingEmails);
        if (p.isInvoiceBilling()) {
            if (b.getLegalName() == null) throw new IllegalArgumentException("Legal name is required while invoices are issued to your organisation");
            if (emails.isEmpty()) throw new IllegalArgumentException("At least one billing email is required while invoices are issued to your organisation");
        }
        p.setBillTo(b);
        p.setBillingEmails(emails);
        stamp(p, by);
        p = mongo.save(p);
        log(org, AuditLog.Action.UPDATED, p, by);
        return p;
    }

    /** Requirements to switch invoice billing on. */
    void assertCanInvoice(Organization org, OrgBillingProfile p) {
        if (org.getBilling() != null && org.getBilling().getManagedBy() == com.braify.feature.billing.model.OrgBilling.ManagedBy.STRIPE) {
            throw new IllegalStateException("This organisation pays through Stripe, which sends its own invoices.");
        }
        if (p.getCurrency() == null) throw new IllegalArgumentException("Set a billing currency first");
        if (p.getBillTo() == null || p.getBillTo().getLegalName() == null) throw new IllegalArgumentException("Bill-to legal name is required");
        if (p.getBillingEmails() == null || p.getBillingEmails().isEmpty()) throw new IllegalArgumentException("Add at least one billing email");
        if (rateCards.effective(org.getId(), p.getCurrency()).card() == null) {
            throw new IllegalArgumentException("No prices in " + p.getCurrency() + " for this organisation's plan ("
                    + org.getSubscriptionPlan() + "). Add a default price list or give the organisation its own prices.");
        }
    }

    static String startDate(String s) {
        try {
            LocalDate d = LocalDate.parse(s.trim());
            if (d.isAfter(LocalDate.now())) throw new IllegalArgumentException("Billing start date can't be in the future");
            if (d.isBefore(LocalDate.of(2020, 1, 1))) throw new IllegalArgumentException("Billing start date is too far in the past");
            return d.toString();
        } catch (DateTimeParseException e) {
            throw new IllegalArgumentException("Billing start date must be yyyy-MM-dd");
        }
    }

    private Organization requireOrg(String orgId) {
        Organization org = orgId == null ? null : mongo.findById(orgId, Organization.class);
        if (org == null || org.isDeleted()) throw new RuntimeException("Organization not found");
        return org;
    }

    private static void stamp(OrgBillingProfile p, AppUser by) {
        p.setUpdatedAt(LocalDateTime.now());
        p.setUpdatedBy(by != null ? by.getEmail() : null);
    }

    private void log(Organization org, AuditLog.Action action, OrgBillingProfile p, AppUser by) {
        try {
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("invoiceBilling", p.isInvoiceBilling());
            c.put("currency", String.valueOf(p.getCurrency()));
            c.put("paymentTermsDays", p.getPaymentTermsDays());
            c.put("billingEmails", p.getBillingEmails().size());
            audit.log(org.getId(), org.getName() + " — billing details", action, AuditLog.ResourceType.ORGANIZATION, 0, c,
                    by != null ? by.getEmail() : "system", org.getId());
        } catch (Exception ignored) { /* auditing never blocks a billing change */ }
    }
}
