package com.braify.feature.invoicing.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.InvoiceSettings;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Draft → issue lifecycle of invoices.
 *
 * <p>Rules: a period may not overlap any other non-void invoice of the same organisation (checked
 * under a short per-org lock, so two requests can't both pass); periods are clamped to the org's
 * billing start date; drafts can be recalculated (manual lines and notes kept) and edited; issuing
 * assigns the next gap-free number of the year, snapshots seller / bill-to details and locks it.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InvoiceService {

    static final int MAX_MANUAL_LINES = 50;
    static final String SYSTEM = "system";

    private final MongoTemplate mongo;
    private final UsageMeter usageMeter;
    private final RateCardService rateCards;
    private final InvoiceSettingsService settings;
    private final AuditLogService audit;

    /** A range (inclusive) not yet covered by any non-void invoice. */
    public record Period(LocalDate from, LocalDate to) {}

    // ── Generate ─────────────────────────────────────────────────────────────

    public Invoice generate(String orgId, LocalDate from, LocalDate to, Invoice.Origin origin, AppUser by) {
        OrgBillingProfile profile = requireInvoicedProfile(orgId);
        LocalDate start = LocalDate.parse(profile.getBillingStartDate());
        if (to != null && to.isBefore(start)) {
            throw new IllegalArgumentException("Invoice billing for this organisation starts on " + start + ".");
        }
        if (from != null && from.isBefore(start)) from = start;
        UsageMeter.validate(from, to);

        Organization org = mongo.findById(orgId, Organization.class);
        lock(orgId);
        try {
            Invoice clash = overlapping(orgId, from, to, null);
            if (clash != null) throw new IllegalStateException(overlapMessage(clash));

            LocalDateTime now = LocalDateTime.now();
            Invoice inv = Invoice.builder()
                    .orgId(orgId)
                    .orgName(org != null ? org.getName() : orgId)
                    .status(Invoice.Status.DRAFT)
                    .origin(origin)
                    .periodFrom(from.toString())
                    .periodTo(to.toString())
                    .note(profile.getInvoiceNote())
                    .createdAt(now)
                    .createdBy(who(by))
                    .build();
            calculate(inv, profile);
            inv.setUpdatedAt(now);
            inv.setUpdatedBy(who(by));
            inv = mongo.insert(inv);
            log(inv, AuditLog.Action.CREATED, Map.of("period", from + " → " + to, "origin", origin.name()), by);
            return inv;
        } finally {
            unlock(orgId);
        }
    }

    /** Re-reads usage, prices, taxes and billing details. Manual lines and notes are kept. */
    public Invoice recalculate(String id, AppUser by) {
        Invoice inv = requireDraft(id);
        OrgBillingProfile profile = requireInvoicedProfile(inv.getOrgId());
        calculate(inv, profile);
        return replaceDraft(inv, by);
    }

    public record ManualLine(String description, BigDecimal quantity, BigDecimal unitPrice) {}

    public Invoice updateDraft(String id, String note, String internalNote, List<ManualLine> manual, AppUser by) {
        Invoice inv = requireDraft(id);
        inv.setNote(BillingValidation.text(note, BillingValidation.MAX_NOTE, "Invoice note"));
        inv.setInternalNote(BillingValidation.text(internalNote, BillingValidation.MAX_LONG_TEXT, "Internal note"));
        if (manual != null) {
            if (manual.size() > MAX_MANUAL_LINES) throw new IllegalArgumentException("At most " + MAX_MANUAL_LINES + " extra lines");
            List<Invoice.Line> lines = new ArrayList<>(inv.getLines().stream().filter(l -> l.getType() != Invoice.Line.Type.MANUAL).toList());
            for (ManualLine m : manual) lines.add(manualLine(m, inv.getCurrency()));
            inv.setLines(lines);
        }
        applyTotals(inv, taxesOf(inv));
        return replaceDraft(inv, by);
    }

    public void deleteDraft(String id, AppUser by) {
        Invoice inv = mongo.findAndRemove(Query.query(Criteria.where("_id").is(id).and("status").is(Invoice.Status.DRAFT)), Invoice.class);
        if (inv == null) {
            if (mongo.findById(id, Invoice.class) == null) throw new RuntimeException("Invoice not found");
            throw new IllegalStateException("Only draft invoices can be deleted.");
        }
        log(inv, AuditLog.Action.DELETED, Map.of("period", inv.getPeriodFrom() + " → " + inv.getPeriodTo()), by);
    }

    // ── Issue ────────────────────────────────────────────────────────────────

    /**
     * Locks the draft, assigns the next number of the year (INV-2026-0001) and snapshots the current
     * seller and bill-to details. Exactly one concurrent caller wins.
     */
    public Invoice issue(String id, AppUser by) {
        LocalDateTime now = LocalDateTime.now();
        // Claim it (a crashed earlier attempt left in ISSUING for > 5 minutes may be retried).
        Invoice inv = mongo.findAndModify(Query.query(new Criteria().andOperator(
                        Criteria.where("_id").is(id),
                        new Criteria().orOperator(
                                Criteria.where("status").is(Invoice.Status.DRAFT),
                                Criteria.where("status").is(Invoice.Status.ISSUING).and("updatedAt").lt(now.minusMinutes(5))))),
                new Update().set("status", Invoice.Status.ISSUING).set("updatedAt", now),
                FindAndModifyOptions.options().returnNew(true), Invoice.class);
        if (inv == null) {
            Invoice existing = mongo.findById(id, Invoice.class);
            if (existing == null) throw new RuntimeException("Invoice not found");
            throw new IllegalStateException(existing.getStatus() == Invoice.Status.ISSUING
                    ? "This invoice is being issued right now." : "Only draft invoices can be issued.");
        }
        try {
            OrgBillingProfile profile = requireInvoicedProfile(inv.getOrgId());
            snapshotParties(inv, profile, settings.get());
            if (inv.getSeller() == null || inv.getSeller().getLegalName() == null) {
                throw new IllegalArgumentException("Add Braify's seller details (Invoicing → Seller details) before issuing.");
            }
            if (inv.getBillTo() == null || inv.getBillTo().getLegalName() == null) {
                throw new IllegalArgumentException("The organisation has no bill-to legal name.");
            }
            if (inv.getBillingEmails() == null || inv.getBillingEmails().isEmpty()) {
                throw new IllegalArgumentException("The organisation has no billing email.");
            }
            if (inv.getTotal() == null || inv.getTotal().signum() < 0) {
                throw new IllegalArgumentException("An invoice total can't be negative. Use a smaller discount.");
            }
            LocalDate today = LocalDate.now();
            inv.setNumber(nextNumber(today.getYear()));
            inv.setIssueDate(today.toString());
            inv.setDueDate(today.plusDays(inv.getPaymentTermsDays()).toString());
            inv.setIssuedAt(LocalDateTime.now());
            inv.setIssuedBy(who(by));
            inv.setStatus(Invoice.Status.ISSUED);
            inv.setAmountPaid(BigDecimal.ZERO.setScale(InvoiceCalculator.scale(inv.getCurrency())));
            inv.setBalance(inv.getTotal());
            inv.setPayments(new ArrayList<>());
            inv.setReminders(new ArrayList<>());
            inv.setRevision(0);
            inv.setUpdatedAt(LocalDateTime.now());
            inv.setUpdatedBy(who(by));
            Invoice saved = mongo.findAndReplace(Query.query(Criteria.where("_id").is(id).and("status").is(Invoice.Status.ISSUING)),
                    inv, FindAndReplaceOptions.options().returnNew(), Invoice.class, "invoices", Invoice.class);
            if (saved == null) throw new IllegalStateException("The invoice changed while it was being issued. Reload and try again.");
            log(saved, AuditLog.Action.UPDATED, Map.of("issued", saved.getNumber(), "total", saved.getTotal().toPlainString() + " " + saved.getCurrency()), by);
            return saved;
        } catch (RuntimeException e) {
            // Back to DRAFT so it can be fixed and issued again.
            mongo.updateFirst(Query.query(Criteria.where("_id").is(id).and("status").is(Invoice.Status.ISSUING)),
                    new Update().set("status", Invoice.Status.DRAFT).unset("number").set("updatedAt", LocalDateTime.now()), Invoice.class);
            throw e;
        }
    }

    /** INV-2026-0001: one counter per year, incremented only when an invoice is actually issued. */
    String nextNumber(int year) {
        String key = "INV-" + year;
        Document c = mongo.findAndModify(Query.query(Criteria.where("_id").is(key)), new Update().inc("seq", 1L),
                FindAndModifyOptions.options().upsert(true).returnNew(true), Document.class, "invoice_counters");
        long seq = c != null && c.get("seq") instanceof Number n ? n.longValue() : 1L;
        return key + "-" + String.format("%04d", seq);
    }

    public void recordEmail(String id, String error) {
        mongo.updateFirst(Query.query(Criteria.where("_id").is(id)),
                error == null ? new Update().set("emailedAt", LocalDateTime.now()).unset("emailError")
                              : new Update().set("emailError", error), Invoice.class);
    }

    // ── Read ─────────────────────────────────────────────────────────────────

    /** For PDFs: a draft shows the current seller / bill-to details and design (not saved). */
    public Invoice forRendering(Invoice inv) {
        if (inv.getStatus() == Invoice.Status.DRAFT) {
            OrgBillingProfile p = mongo.findById(inv.getOrgId(), OrgBillingProfile.class);
            if (p != null) snapshotParties(inv, p, settings.get());
        }
        return inv;
    }

    /** A made-up invoice with the current seller settings, to preview the design. */
    public Invoice sample() {
        InvoiceSettings s = settings.get();
        Invoice inv = Invoice.builder().orgName("Sample Customer").currency("USD").status(Invoice.Status.ISSUED)
                .number("INV-" + LocalDate.now().getYear() + "-0001")
                .periodFrom(LocalDate.now().withDayOfMonth(1).minusMonths(1).toString())
                .periodTo(LocalDate.now().withDayOfMonth(1).minusDays(1).toString())
                .issueDate(LocalDate.now().toString()).dueDate(LocalDate.now().plusDays(30).toString())
                .billTo(OrgBillingProfile.BillTo.builder().legalName("Sample Customer Ltd").addressLine1("12 Example Road")
                        .city("Nairobi").country("Kenya").taxId("P000000000X").build())
                .billingEmails(List.of("accounts@customer.example"))
                .note("PO 4500012345")
                .build();
        snapshotParties(inv, OrgBillingProfile.builder().billTo(inv.getBillTo()).billingEmails(inv.getBillingEmails()).paymentTermsDays(30).build(), s);
        List<Invoice.Line> lines = new ArrayList<>();
        lines.add(Invoice.Line.builder().id("1").type(Invoice.Line.Type.FEE).description("Monthly fee - Growth plan")
                .quantity(BigDecimal.ONE).billable(BigDecimal.ONE).unit("month").unitPrice(new BigDecimal("599")).amount(new BigDecimal("599.00")).build());
        lines.add(Invoice.Line.builder().id("2").type(Invoice.Line.Type.USAGE).metric(com.braify.feature.invoicing.model.BillingMetric.ESIGN_DOCS)
                .description("E-sign documents").quantity(new BigDecimal("640")).included(new BigDecimal("500")).billable(new BigDecimal("140"))
                .unit("document").unitPrice(new BigDecimal("0.90")).amount(new BigDecimal("126.00")).build());
        lines.add(Invoice.Line.builder().id("3").type(Invoice.Line.Type.USAGE).metric(com.braify.feature.invoicing.model.BillingMetric.EMAILS)
                .description("Emails sent").quantity(new BigDecimal("8214")).included(new BigDecimal("40000")).billable(BigDecimal.ZERO)
                .unit("email").unitPrice(new BigDecimal("0.0015")).amount(new BigDecimal("0.00")).build());
        lines.add(Invoice.Line.builder().id("4").type(Invoice.Line.Type.USAGE).metric(com.braify.feature.invoicing.model.BillingMetric.USERS)
                .description("Active users - highest in period").quantity(new BigDecimal("44")).included(new BigDecimal("40")).billable(new BigDecimal("4"))
                .unit("user").unitPrice(new BigDecimal("10")).amount(new BigDecimal("40.00")).build());
        inv.setLines(lines);
        applyTotals(inv, List.of(new OrgBillingProfile.Tax("VAT", new BigDecimal("16"))));
        return inv;
    }

    public Invoice get(String id) {
        Invoice inv = mongo.findById(id, Invoice.class);
        if (inv == null) throw new RuntimeException("Invoice not found");
        return inv;
    }

    public Page<Invoice> list(String orgId, List<Invoice.Status> statuses, String q, LocalDate from, LocalDate to, int page, int size) {
        List<Criteria> and = new ArrayList<>();
        if (orgId != null && !orgId.isBlank()) and.add(Criteria.where("orgId").is(orgId));
        if (statuses != null && !statuses.isEmpty()) and.add(Criteria.where("status").in(statuses));
        if (from != null) and.add(Criteria.where("periodTo").gte(from.toString()));
        if (to != null) and.add(Criteria.where("periodFrom").lte(to.toString()));
        if (q != null && !q.isBlank()) {
            String rx = Pattern.quote(q.trim().length() > 100 ? q.trim().substring(0, 100) : q.trim());
            and.add(new Criteria().orOperator(Criteria.where("number").regex(rx, "i"), Criteria.where("orgName").regex(rx, "i")));
        }
        Query query = and.isEmpty() ? new Query() : Query.query(new Criteria().andOperator(and));
        long total = mongo.count(query, Invoice.class);
        Pageable p = PageRequest.of(Math.max(page, 0), Math.min(Math.max(size, 1), 100),
                Sort.by(Sort.Order.desc("periodTo"), Sort.Order.desc("createdAt")));
        query.with(p);
        query.fields().exclude("lines", "rateCard", "seller", "paymentInstructions", "internalNote", "payments", "reminders");
        return new PageImpl<>(mongo.find(query, Invoice.class), p, total);
    }

    /** Non-void invoices' periods for one org, newest first (for the "already invoiced" view). */
    public List<Invoice> coverage(String orgId) {
        Query q = Query.query(Criteria.where("orgId").is(orgId).and("status").ne(Invoice.Status.VOID))
                .with(Sort.by(Sort.Direction.DESC, "periodFrom"));
        q.fields().include("number", "status", "periodFrom", "periodTo", "total", "currency");
        return mongo.find(q, Invoice.class);
    }

    /** Parts of [from, to] that no non-void invoice covers yet. */
    public List<Period> uncovered(String orgId, LocalDate from, LocalDate to) {
        Query q = Query.query(Criteria.where("orgId").is(orgId).and("status").ne(Invoice.Status.VOID)
                .and("periodFrom").lte(to.toString()).and("periodTo").gte(from.toString()));
        q.fields().include("periodFrom", "periodTo");
        List<Period> taken = mongo.find(q, Invoice.class).stream()
                .map(i -> new Period(LocalDate.parse(i.getPeriodFrom()), LocalDate.parse(i.getPeriodTo()))).toList();
        return gaps(from, to, taken);
    }

    static List<Period> gaps(LocalDate from, LocalDate to, List<Period> taken) {
        List<Period> sorted = taken.stream().sorted(Comparator.comparing(Period::from)).toList();
        List<Period> out = new ArrayList<>();
        LocalDate cursor = from;
        for (Period t : sorted) {
            if (t.to().isBefore(cursor)) continue;
            if (t.from().isAfter(to)) break;
            if (t.from().isAfter(cursor)) out.add(new Period(cursor, t.from().minusDays(1)));
            cursor = t.to().plusDays(1);
            if (cursor.isAfter(to)) return out;
        }
        if (!cursor.isAfter(to)) out.add(new Period(cursor, to));
        return out;
    }

    // ── Internals ────────────────────────────────────────────────────────────

    /** Lines, totals and snapshots from the current settings (keeps MANUAL lines). */
    void calculate(Invoice inv, OrgBillingProfile profile) {
        LocalDate from = LocalDate.parse(inv.getPeriodFrom()), to = LocalDate.parse(inv.getPeriodTo());
        RateCardService.Effective eff = rateCards.effective(inv.getOrgId(), profile.getCurrency());
        if (eff.card() == null) {
            throw new IllegalArgumentException("No prices in " + profile.getCurrency() + " for this organisation. Set them on its Invoicing tab.");
        }
        List<Invoice.Line> lines = new ArrayList<>(InvoiceCalculator.lines(from, to, eff.card(), usageMeter.measure(inv.getOrgId(), from, to)));
        if (inv.getLines() != null) {
            inv.getLines().stream().filter(l -> l.getType() == Invoice.Line.Type.MANUAL).forEach(lines::add);
        }
        inv.setCurrency(eff.card().getCurrency());
        inv.setLines(lines);
        inv.setRateCardSource(eff.source());
        inv.setRateCard(eff.card());
        snapshotParties(inv, profile, settings.get());
        applyTotals(inv, profile.getTaxes());
        inv.setCalculatedAt(LocalDateTime.now());
    }

    static void snapshotParties(Invoice inv, OrgBillingProfile p, InvoiceSettings s) {
        inv.setBillTo(p.getBillTo());
        inv.setBillingEmails(p.getBillingEmails());
        inv.setPaymentTermsDays(p.getPaymentTermsDays());
        inv.setSeller(s.getSeller());
        inv.setSellerEmail(s.getSellerEmail());
        inv.setSellerPhone(s.getSellerPhone());
        inv.setSellerWebsite(s.getSellerWebsite());
        inv.setPaymentInstructions(s.getPaymentInstructions());
        inv.setFooterNote(s.getFooterNote());
        inv.setSellerLogoFileId(s.getLogoFileId());
        inv.setBrandColor(s.getBrandColor());
        inv.setStandardNotes(InvoiceSettingsService.noteLines(s.getInvoiceNotes()));
    }

    static void applyTotals(Invoice inv, List<OrgBillingProfile.Tax> taxes) {
        InvoiceCalculator.Totals t = InvoiceCalculator.totals(inv.getLines(), taxes, inv.getCurrency());
        inv.setSubtotal(t.subtotal());
        inv.setTaxes(t.taxes());
        inv.setTaxTotal(t.taxTotal());
        inv.setTotal(t.total());
    }

    private static List<OrgBillingProfile.Tax> taxesOf(Invoice inv) {
        return inv.getTaxes() == null ? List.of()
                : inv.getTaxes().stream().map(t -> new OrgBillingProfile.Tax(t.getName(), t.getRatePercent())).toList();
    }

    static Invoice.Line manualLine(ManualLine m, String currency) {
        if (m == null) throw new IllegalArgumentException("Empty line");
        String desc = BillingValidation.text(m.description(), 200, "Line description");
        if (desc == null) throw new IllegalArgumentException("Each extra line needs a description");
        BigDecimal qty = signed(m.quantity() != null ? m.quantity() : BigDecimal.ONE, 4, "Quantity");
        BigDecimal price = signed(m.unitPrice(), 6, "Unit price");
        return Invoice.Line.builder()
                .id(UUID.randomUUID().toString())
                .type(Invoice.Line.Type.MANUAL)
                .description(desc)
                .quantity(qty)
                .billable(qty)
                .unitPrice(price)
                .amount(InvoiceCalculator.manualAmount(qty, price, currency))
                .build();
    }

    private static BigDecimal signed(BigDecimal v, int scale, String what) {
        if (v == null) throw new IllegalArgumentException(what + " is required");
        BigDecimal abs = BillingValidation.amount(v.abs(), scale, what);
        return v.signum() < 0 ? abs.negate() : abs;
    }

    private Invoice requireDraft(String id) {
        Invoice inv = get(id);
        if (inv.getStatus() != Invoice.Status.DRAFT) throw new IllegalStateException("Only draft invoices can be changed.");
        return inv;
    }

    private Invoice replaceDraft(Invoice inv, AppUser by) {
        inv.setUpdatedAt(LocalDateTime.now());
        inv.setUpdatedBy(who(by));
        Invoice saved = mongo.findAndReplace(Query.query(Criteria.where("_id").is(inv.getId()).and("status").is(Invoice.Status.DRAFT)),
                inv, FindAndReplaceOptions.options().returnNew(), Invoice.class, "invoices", Invoice.class);
        if (saved == null) throw new IllegalStateException("The invoice is no longer a draft. Reload the page.");
        return saved;
    }

    OrgBillingProfile requireInvoicedProfile(String orgId) {
        OrgBillingProfile p = orgId == null ? null : mongo.findById(orgId, OrgBillingProfile.class);
        if (p == null || !p.isInvoiceBilling() || p.getBillingStartDate() == null) {
            throw new IllegalStateException("Invoice billing is off for this organisation. Turn it on in its Invoicing tab first.");
        }
        return p;
    }

    Invoice overlapping(String orgId, LocalDate from, LocalDate to, String excludeId) {
        Criteria c = Criteria.where("orgId").is(orgId).and("status").ne(Invoice.Status.VOID)
                .and("periodFrom").lte(to.toString()).and("periodTo").gte(from.toString());
        if (excludeId != null) c = c.and("_id").ne(excludeId);
        return mongo.findOne(Query.query(c), Invoice.class);
    }

    static String overlapMessage(Invoice clash) {
        String which = clash.getNumber() != null ? "invoice " + clash.getNumber()
                : "a draft invoice";
        return "This period overlaps " + which + " (" + clash.getPeriodFrom() + " → " + clash.getPeriodTo() + "). "
                + (clash.getNumber() != null ? "Void it first to bill this period again." : "Delete or adjust that draft first.");
    }

    /** Per-org generation lock on the billing profile (2 minutes, released when done). */
    private void lock(String orgId) {
        LocalDateTime now = LocalDateTime.now();
        OrgBillingProfile p = mongo.findAndModify(Query.query(new Criteria().andOperator(
                        Criteria.where("_id").is(orgId),
                        new Criteria().orOperator(Criteria.where("generationLockUntil").is(null),
                                Criteria.where("generationLockUntil").lt(now)))),
                new Update().set("generationLockUntil", now.plusMinutes(2)), OrgBillingProfile.class);
        if (p == null) throw new IllegalStateException("An invoice is being generated for this organisation right now. Try again in a moment.");
    }

    private void unlock(String orgId) {
        try {
            mongo.updateFirst(Query.query(Criteria.where("_id").is(orgId)), new Update().unset("generationLockUntil"), OrgBillingProfile.class);
        } catch (Exception e) {
            log.warn("Could not release the invoice lock for org {} (expires in 2 minutes): {}", orgId, e.getMessage());
        }
    }

    private static String who(AppUser by) {
        return by != null ? by.getEmail() : SYSTEM;
    }

    private void log(Invoice inv, AuditLog.Action action, Map<String, Object> changes, AppUser by) {
        try {
            audit.log(inv.getId(), (inv.getNumber() != null ? inv.getNumber() : "Draft invoice") + " — " + inv.getOrgName(),
                    action, AuditLog.ResourceType.ORGANIZATION, 0, changes, who(by), inv.getOrgId());
        } catch (Exception ignored) { /* auditing never blocks billing */ }
    }
}
