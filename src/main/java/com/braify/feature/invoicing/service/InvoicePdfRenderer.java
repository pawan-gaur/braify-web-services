package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.storage.model.StoredFile;
import com.braify.feature.storage.service.StorageService;
import com.openhtmltopdf.pdfboxout.PdfRendererBuilder;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Renders invoices and credit notes to PDF from their stored data (an issued invoice never changes,
 * so the PDF is re-created on demand and is always identical). Every value is HTML-escaped; amounts
 * use the currency code and ASCII only, so the built-in PDF font can draw everything.
 */
@Slf4j
@Component
public class InvoicePdfRenderer {

    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);
    private static final Pattern HEX = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    static final String DEFAULT_COLOR = InvoiceSettingsService.DEFAULT_COLOR;

    private final ObjectProvider<StorageService> storage;

    public InvoicePdfRenderer(ObjectProvider<StorageService> storage) {
        this.storage = storage;
    }

    public byte[] render(Invoice inv) {
        byte[] pdf = toPdf(html(inv, false));
        return pages(pdf) > 1 ? toPdf(html(inv, true)) : pdf;   // try the denser layout before using a second page
    }

    public byte[] render(CreditNote cn) {
        return toPdf(html(cn));
    }

    static int pages(byte[] pdf) {
        try (org.apache.pdfbox.pdmodel.PDDocument d = org.apache.pdfbox.pdmodel.PDDocument.load(pdf)) {
            return d.getNumberOfPages();
        } catch (Exception e) {
            return 1;
        }
    }

    private static byte[] toPdf(String html) {
        try (ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            org.jsoup.nodes.Document doc = Jsoup.parse(html);
            PdfRendererBuilder b = new PdfRendererBuilder();
            b.useFastMode();
            // Invoices are self-contained: never fetch anything (remote or local) while rendering.
            b.useUriResolver((baseUri, uri) -> uri != null && uri.regionMatches(true, 0, "data:", 0, 5) ? uri : null);
            b.withW3cDocument(new org.jsoup.helper.W3CDom().fromJsoup(doc), null);
            b.toStream(out);
            b.run();
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Could not create the PDF: " + e.getMessage(), e);
        }
    }

    public static String fileName(Invoice inv) {
        String base = inv.getNumber() != null ? inv.getNumber() : "draft-" + inv.getOrgName() + "-" + inv.getPeriodFrom();
        return base.replaceAll("[^A-Za-z0-9._-]+", "-") + ".pdf";
    }

    public static String fileName(CreditNote cn) {
        return cn.getNumber().replaceAll("[^A-Za-z0-9._-]+", "-") + ".pdf";
    }

    // ── Invoice ──────────────────────────────────────────────────────────────

    String html(Invoice inv) {
        return html(inv, false);
    }

    String html(Invoice inv, boolean compact) {
        boolean draft = inv.getNumber() == null;
        String cur = inv.getCurrency();
        String accent = color(inv.getBrandColor());

        StringBuilder rows = new StringBuilder();
        for (Invoice.Line l : inv.getLines()) rows.append(lineRow(l, cur));

        boolean paidSome = inv.getAmountPaid() != null && inv.getAmountPaid().signum() > 0;
        BigDecimal due = paidSome && inv.getBalance() != null ? inv.getBalance() : inv.getTotal();
        StringBuilder totals = new StringBuilder();
        totals.append(totalRow("Subtotal", InvoiceCalculator.money(inv.getSubtotal(), cur), ""));
        for (Invoice.TaxLine t : inv.getTaxes()) {
            totals.append(totalRow(t.getName() + " (" + InvoiceCalculator.plain(t.getRatePercent()) + "%)", InvoiceCalculator.money(t.getAmount(), cur), ""));
        }
        totals.append(totalRow("Total", InvoiceCalculator.money(inv.getTotal(), cur), "strong"));
        if (paidSome) totals.append(totalRow("Paid", "-" + InvoiceCalculator.money(inv.getAmountPaid(), cur), ""));
        totals.append("<tr class='grand'><td>" + (paidSome ? "Balance due" : "Amount due") + "</td><td class='r'>"
                + e(InvoiceCalculator.money(due, cur)) + "</td></tr>");

        String status = draft ? "<span class='pill draft'>DRAFT</span>"
                : inv.getStatus() == Invoice.Status.PAID ? "<span class='pill paid'>PAID</span>"
                : inv.getStatus() == Invoice.Status.VOID ? "<span class='pill void'>VOID"
                    + (inv.getCreditNoteNumber() != null ? " &#183; " + e(inv.getCreditNoteNumber()) : "") + "</span>"
                : inv.getStatus() == Invoice.Status.OVERDUE ? "<span class='pill overdue'>OVERDUE</span>" : "";

        List<String> notes = new ArrayList<>();
        if (inv.getNote() != null) notes.add(inv.getNote());
        if (inv.getStandardNotes() != null) notes.addAll(inv.getStandardNotes());
        boolean anyEstimated = inv.getLines().stream().anyMatch(Invoice.Line::isEstimated);

        String side = (inv.getPaymentInstructions() != null
                    ? "<div class='box'><div class='label'>How to pay</div>" + multiline(inv.getPaymentInstructions()) + "</div>" : "")
                + notesBlock(notes, anyEstimated);
        return head(accent, draft ? "DRAFT - not a valid invoice  |  " : "", compact)
                + header(inv.getSellerLogoFileId(), inv.getSeller(), "Invoice", draft ? "" : inv.getNumber(), status)
                + "<table class='meta'><tr>"
                + metaCell("Issue date", draft ? "-" : e(date(inv.getIssueDate())))
                + metaCell("Due date", draft ? "-" : e(date(inv.getDueDate())))
                + metaCell("Billing period", e(date(inv.getPeriodFrom()) + " - " + date(inv.getPeriodTo())))
                + "<td class='amount'><div class='k'>" + (paidSome ? "Balance due" : "Amount due") + "</div><div class='big'>"
                + e(InvoiceCalculator.money(due, cur)) + "</div></td>"
                + "</tr></table>"
                + parties(inv.getSeller(), inv.getSellerEmail(), inv.getSellerPhone(), inv.getSellerWebsite(), "Bill to", inv.getBillTo(), inv.getBillingEmails())
                + "<table class='lines'><thead><tr><th>Description</th><th class='r'>Used</th><th class='r'>Included</th>"
                + "<th class='r'>Charged</th><th class='r'>Rate</th><th class='r'>Amount</th></tr></thead><tbody>"
                + rows + "</tbody></table>"
                + bottom(side, totals.toString())
                + footer(inv.getFooterNote())
                + "</body></html>";
    }

    private static String lineRow(Invoice.Line l, String cur) {
        boolean usage = l.getType() == Invoice.Line.Type.USAGE;
        boolean free = l.getAmount() != null && l.getAmount().signum() == 0;
        String desc = e(l.getDescription()) + (l.isEstimated() ? " <span class='est'>estimated</span>" : "");
        String used, included, charged;
        if (usage) {
            String unit = l.getMetric() != null ? l.getMetric().units(l.getQuantity()) : l.getUnit();
            used = InvoiceCalculator.plain(l.getQuantity()) + " <span class='u'>" + e(unit) + "</span>";
            included = l.getIncluded() != null && l.getIncluded().signum() > 0 ? InvoiceCalculator.plain(l.getIncluded()) : "-";
            charged = InvoiceCalculator.plain(l.getBillable());
        } else {
            used = "";
            included = "";
            charged = InvoiceCalculator.plain(l.getBillable()) + (l.getType() == Invoice.Line.Type.FEE ? " <span class='u'>month</span>" : "");
        }
        String rate = e(InvoiceCalculator.price(l.getUnitPrice(), cur))
                + (usage && l.getMetric() != null ? " <span class='u'>/ " + e(l.getMetric().unit) + "</span>" : "");
        String amount = usage && free ? "<span class='incl'>Included</span>" : e(InvoiceCalculator.money(l.getAmount(), cur));
        return "<tr" + (usage && free ? " class='free'" : "") + "><td>" + desc + "</td><td class='r'>" + used + "</td><td class='r'>" + included
                + "</td><td class='r'>" + charged + "</td><td class='r'>" + rate + "</td><td class='r amt'>" + amount + "</td></tr>";
    }

    // ── Credit note ──────────────────────────────────────────────────────────

    String html(CreditNote cn) {
        String cur = cn.getCurrency();
        String accent = color(cn.getBrandColor());
        StringBuilder totals = new StringBuilder();
        totals.append(totalRow("Subtotal", "-" + InvoiceCalculator.money(cn.getSubtotal(), cur), ""));
        for (Invoice.TaxLine t : cn.getTaxes()) {
            totals.append(totalRow(t.getName() + " (" + InvoiceCalculator.plain(t.getRatePercent()) + "%)", "-" + InvoiceCalculator.money(t.getAmount(), cur), ""));
        }
        totals.append("<tr class='grand'><td>Total credited</td><td class='r'>-" + e(InvoiceCalculator.money(cn.getTotal(), cur)) + "</td></tr>");
        return head(accent, "", false)
                + header(cn.getSellerLogoFileId(), cn.getSeller(), "Credit note", cn.getNumber(), "")
                + "<table class='meta'><tr>"
                + metaCell("Date", e(date(cn.getIssueDate())))
                + metaCell("For invoice", e(cn.getInvoiceNumber()))
                + metaCell("Billing period", e(date(cn.getPeriodFrom()) + " - " + date(cn.getPeriodTo())))
                + "<td class='amount'><div class='k'>Credited</div><div class='big'>-" + e(InvoiceCalculator.money(cn.getTotal(), cur)) + "</div></td>"
                + "</tr></table>"
                + parties(cn.getSeller(), cn.getSellerEmail(), cn.getSellerPhone(), cn.getSellerWebsite(), "Credit to", cn.getBillTo(), null)
                + "<table class='lines'><thead><tr><th>Description</th><th class='r'>Amount</th></tr></thead><tbody>"
                + "<tr><td>Cancellation of invoice " + e(cn.getInvoiceNumber()) + " (" + e(date(cn.getPeriodFrom()) + " - " + date(cn.getPeriodTo())) + ")</td>"
                + "<td class='r amt'>-" + e(InvoiceCalculator.money(cn.getSubtotal(), cur)) + "</td></tr></tbody></table>"
                + bottom(notesBlock(List.of("Reason: " + cn.getReason(), "Invoice " + cn.getInvoiceNumber() + " is cancelled and doesn't need to be paid."), false),
                        totals.toString())
                + footer(cn.getFooterNote())
                + "</body></html>";
    }

    // ── Shared pieces ────────────────────────────────────────────────────────

    private static String head(String accent, String footerPrefix, boolean compact) {
        String pad = compact ? "3px 6px" : "5px 8px";
        return "<!DOCTYPE html><html><head><meta charset='utf-8'/><style>"
                + "@page{size:A4;margin:" + (compact ? "9mm 11mm 13mm 11mm" : "11mm 13mm 15mm 13mm") + ";"
                + "@bottom-left{content:'" + footerPrefix + "Page ' counter(page) ' of ' counter(pages);font-family:Helvetica,Arial,sans-serif;font-size:7pt;color:#94A3B8;}}"
                + "body{font-family:Helvetica,Arial,sans-serif;font-size:" + (compact ? "7.8pt" : "8.6pt") + ";color:#1E293B;margin:0;}"
                + "table{border-collapse:collapse;width:100%;} td,th{vertical-align:top;} tr{page-break-inside:avoid;}"
                + ".r{text-align:right;} .u{color:#94A3B8;font-size:7pt;} .est{color:#B45309;font-size:6.8pt;}"
                + ".band{height:4px;background:" + accent + ";margin-bottom:" + (compact ? "8px" : "12px") + ";}"
                + ".brand td{vertical-align:middle;} .logo{max-height:" + (compact ? "36px" : "42px") + ";max-width:180px;}"
                + ".seller-name{font-size:14pt;font-weight:bold;color:#0F172A;}"
                + ".title{font-size:" + (compact ? "19pt" : "22pt") + ";font-weight:bold;color:" + accent + ";letter-spacing:1px;text-transform:uppercase;}"
                + ".number{font-size:9.5pt;color:#475569;margin-top:1px;}"
                + ".pill{display:inline-block;font-size:7.5pt;font-weight:bold;padding:1px 7px;border:1.5px solid;margin-top:3px;}"
                + ".draft{color:#DC2626;} .paid{color:#15803D;} .void{color:#64748B;} .overdue{color:#B91C1C;}"
                + ".meta{margin-top:" + (compact ? "8px" : "12px") + ";background:#F8FAFC;border:1px solid #E2E8F0;}"
                + ".meta td{padding:" + (compact ? "5px 9px" : "7px 10px") + ";border-right:1px solid #E2E8F0;}"
                + ".meta td.amount{border-right:none;background:" + accent + ";color:#FFFFFF;text-align:right;}"
                + ".k{font-size:6.6pt;text-transform:uppercase;letter-spacing:0.8px;color:#64748B;margin-bottom:2px;} .amount .k{color:#FFFFFF;}"
                + ".v{font-size:9pt;font-weight:bold;color:#0F172A;} .big{font-size:" + (compact ? "12pt" : "13pt") + ";font-weight:bold;}"
                + ".parties{margin-top:" + (compact ? "8px" : "12px") + ";} .parties td{width:50%;padding-right:14px;line-height:1.35;}"
                + ".label{font-size:6.6pt;text-transform:uppercase;letter-spacing:0.8px;color:" + accent + ";font-weight:bold;margin-bottom:3px;}"
                + ".lines{margin-top:" + (compact ? "8px" : "12px") + ";} .lines th{background:" + accent + ";color:#FFFFFF;font-size:7pt;text-transform:uppercase;letter-spacing:0.5px;text-align:left;padding:" + pad + ";}"
                + ".lines th.r{text-align:right;} .lines td{padding:" + pad + ";border-bottom:1px solid #E2E8F0;}"
                + ".lines tr.free td{color:#64748B;} .amt{font-weight:bold;white-space:nowrap;} .incl{color:#15803D;font-weight:normal;font-size:7.5pt;}"
                + ".bottom{margin-top:" + (compact ? "6px" : "10px") + ";} .bottom td.left{width:55%;padding-right:16px;} .bottom td.right{width:45%;}"
                + ".totals td{padding:" + (compact ? "2px 6px" : "3px 8px") + ";}"
                + ".totals tr.strong td{font-weight:bold;border-top:1px solid #CBD5E1;}"
                + ".totals tr.grand td{background:" + accent + ";color:#FFFFFF;font-weight:bold;font-size:10pt;padding:" + (compact ? "5px 6px" : "7px 8px") + ";}"
                + ".box{border-left:3px solid " + accent + ";background:#F8FAFC;padding:" + (compact ? "5px 8px" : "7px 10px") + ";line-height:1.35;margin-bottom:8px;}"
                + ".notes h3{font-size:9pt;margin:0 0 4px 0;color:#0F172A;}"
                + ".notes ul{margin:0;padding-left:14px;} .notes li{margin-bottom:2px;line-height:1.35;}"
                + ".small{color:#94A3B8;font-size:6.8pt;margin-top:4px;}"
                + ".foot{margin-top:" + (compact ? "8px" : "14px") + ";padding-top:6px;border-top:1px solid #E2E8F0;text-align:center;color:#64748B;font-size:8pt;}"
                + "</style></head><body><div class='band'></div>";
    }

    private String header(String logoFileId, OrgBillingProfile.BillTo seller, String title, String number, String status) {
        String logo = logoDataUri(logoFileId);
        String left = logo != null
                ? "<img class='logo' src='" + logo + "'/>"
                : "<div class='seller-name'>" + e(seller != null && seller.getLegalName() != null ? seller.getLegalName() : "") + "</div>";
        return "<table class='brand'><tr><td>" + left + "</td>"
                + "<td class='r'><div class='title'>" + e(title) + "</div><div class='number'>" + e(number) + "</div>" + status + "</td></tr></table>";
    }

    /** Payment details and notes on the left, totals on the right — keeps the invoice to one page. */
    private static String bottom(String left, String totals) {
        return "<table class='bottom'><tr><td class='left'>" + left + "</td><td class='right'><table class='totals'>" + totals + "</table></td></tr></table>";
    }

    private static String metaCell(String k, String v) {
        return "<td><div class='k'>" + e(k) + "</div><div class='v'>" + v + "</div></td>";
    }

    private static String totalRow(String k, String v, String cls) {
        return "<tr" + (cls.isEmpty() ? "" : " class='" + cls + "'") + "><td>" + e(k) + "</td><td class='r'>" + e(v) + "</td></tr>";
    }

    private static String parties(OrgBillingProfile.BillTo seller, String email, String phone, String web,
                                  String toLabel, OrgBillingProfile.BillTo to, List<String> toEmails) {
        String contact = join(" &#183; ", e(email), e(phone), e(web));
        String toContact = toEmails != null && !toEmails.isEmpty() ? e(String.join(", ", toEmails)) : "";
        return "<table class='parties'><tr><td><div class='label'>From</div>" + party(seller)
                + (contact.isEmpty() ? "" : "<div class='u'>" + contact + "</div>") + "</td>"
                + "<td><div class='label'>" + e(toLabel) + "</div>" + party(to)
                + (toContact.isEmpty() ? "" : "<div class='u'>" + toContact + "</div>") + "</td></tr></table>";
    }

    static String party(OrgBillingProfile.BillTo p) {
        if (p == null) return "<span class='u'>-</span>";
        List<String> lines = new ArrayList<>();
        if (p.getLegalName() != null) lines.add("<b>" + e(p.getLegalName()) + "</b>");
        String street = join(", ", p.getAddressLine1(), p.getAddressLine2());
        if (!street.isEmpty()) lines.add(e(street));
        String cityLine = join(", ", p.getCity(), p.getState(), p.getPostalCode(), p.getCountry());
        if (!cityLine.isEmpty()) lines.add(e(cityLine));
        if (p.getTaxId() != null) lines.add("Tax ID: " + e(p.getTaxId()));
        return String.join("<br/>", lines);
    }

    private static String notesBlock(List<String> notes, boolean estimated) {
        if (notes.isEmpty() && !estimated) return "";
        StringBuilder b = new StringBuilder("<div class='notes'>");
        if (!notes.isEmpty()) {
            b.append("<h3>Notes:</h3><ul>");
            for (String n : notes) b.append("<li>").append(multiline(n)).append("</li>");
            b.append("</ul>");
        }
        if (estimated) {
            b.append("<div class='small'>Lines marked <span class='est'>estimated</span> are prorated from monthly totals because daily figures weren't recorded for that period.</div>");
        }
        return b.append("</div>").toString();
    }

    private static String footer(String note) {
        return note != null ? "<div class='foot'>" + e(note) + "</div>" : "";
    }

    /** The seller logo as a data URI (PNG / JPEG / GIF), or null — a missing logo never breaks the PDF. */
    private String logoDataUri(String fileId) {
        if (fileId == null || storage == null) return null;
        try {
            StorageService s = storage.getIfAvailable();
            if (s == null) return null;
            StoredFile f = s.get(fileId);
            String type = f.getContentType() != null ? f.getContentType().toLowerCase() : "";
            if (!InvoiceSettingsService.LOGO_TYPES.contains(type)) return null;
            return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(s.read(f));
        } catch (Exception ex) {
            log.warn("Invoice logo {} unavailable: {}", fileId, ex.getMessage());
            return null;
        }
    }

    static String color(String c) {
        return c != null && HEX.matcher(c).matches() ? c : DEFAULT_COLOR;
    }

    private static String join(String sep, String... parts) {
        List<String> ok = new ArrayList<>();
        for (String p : parts) if (p != null && !p.isBlank()) ok.add(p);
        return String.join(sep, ok);
    }

    private static String multiline(String s) {
        return e(s).replace("\n", "<br/>");
    }

    private static String date(String iso) {
        if (iso == null) return "-";
        try { return LocalDate.parse(iso).format(D); } catch (Exception ex) { return iso; }
    }

    static String e(String s) {
        return s == null ? "" : HtmlUtils.htmlEscape(s, "UTF-8");
    }
}
