package com.braify.feature.invoicing.service;

import com.braify.config.infra.email.EmailBrandVars;
import com.braify.config.infra.email.EmailDispatcher;
import com.braify.feature.email.model.EmailTemplate;
import com.braify.feature.emaillog.model.EmailLog;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.internaltemplate.InternalEmailTemplateService;
import com.braify.feature.internaltemplate.InternalTemplateCodes;
import com.braify.feature.internaltemplate.InternalTemplateProvider;
import com.braify.feature.internaltemplate.InternalTemplateSeed;
import com.braify.feature.invoicing.model.CreditNote;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Emails invoices, payment reminders and credit notes (PDF attached) to an organisation's billing
 * contacts through the platform email provider. Logged with no org id: mail Braify sends to bill a
 * customer must not count as the customer's own email usage.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class InvoiceMailer implements InternalTemplateProvider {

    private static final DateTimeFormatter D = DateTimeFormatter.ofPattern("d MMM yyyy", Locale.ENGLISH);

    private final ObjectProvider<EmailDispatcher> dispatcher;
    private final ObjectProvider<EmailLogService> emailLog;
    private final ObjectProvider<InternalEmailTemplateService> templates;
    private final ObjectProvider<EmailBrandVars> brandVars;

    /** @return null when every address was sent, otherwise the failures ("a@x: reason; …") */
    public String send(Invoice inv, byte[] pdf, String sentBy) {
        Map<String, Object> vars = invoiceVars(inv);
        return deliver(inv.getBillingEmails(), InternalTemplateCodes.INVOICE_ISSUED, SUBJECT, HTML, vars,
                pdf, InvoicePdfRenderer.fileName(inv), sellerName(inv.getSeller()), inv.getId(), sentBy);
    }

    /** Payment reminder for an open invoice; {@code key} is D-3, D0, D+7, … */
    public String sendReminder(Invoice inv, byte[] pdf, String key) {
        Map<String, Object> vars = invoiceVars(inv);
        vars.put("balance", esc(InvoiceCalculator.money(inv.getBalance(), inv.getCurrency())));
        String headline;
        if ("D-3".equals(key)) headline = "Your invoice is due on " + date(inv.getDueDate());
        else if ("D0".equals(key)) headline = "Your invoice is due today";
        else headline = "Your invoice is overdue (was due " + date(inv.getDueDate()) + ")";
        vars.put("headline", esc(headline));
        return deliver(inv.getBillingEmails(), InternalTemplateCodes.INVOICE_REMINDER, REMINDER_SUBJECT, REMINDER_HTML, vars,
                pdf, InvoicePdfRenderer.fileName(inv), sellerName(inv.getSeller()), inv.getId(), "system");
    }

    public String sendCreditNote(CreditNote cn, byte[] pdf, String sentBy) {
        Map<String, Object> vars = base(cn.getSeller(), cn.getBillTo(), cn.getOrgName());
        vars.put("creditNoteNumber", esc(cn.getNumber()));
        vars.put("invoiceNumber", esc(cn.getInvoiceNumber()));
        vars.put("total", esc(InvoiceCalculator.money(cn.getTotal(), cn.getCurrency())));
        vars.put("reason", esc(cn.getReason()));
        return deliver(cn.getBillingEmails(), InternalTemplateCodes.CREDIT_NOTE_ISSUED, CN_SUBJECT, CN_HTML, vars,
                pdf, InvoicePdfRenderer.fileName(cn), sellerName(cn.getSeller()), cn.getInvoiceId(), sentBy);
    }

    private Map<String, Object> invoiceVars(Invoice inv) {
        Map<String, Object> vars = base(inv.getSeller(), inv.getBillTo(), inv.getOrgName());
        vars.put("invoiceNumber", esc(inv.getNumber()));
        vars.put("period", esc(date(inv.getPeriodFrom()) + " – " + date(inv.getPeriodTo())));
        vars.put("total", esc(InvoiceCalculator.money(inv.getTotal(), inv.getCurrency())));
        vars.put("dueDate", esc(date(inv.getDueDate())));
        vars.put("paymentInstructions", inv.getPaymentInstructions() != null
                ? esc(inv.getPaymentInstructions()).replace("\n", "<br/>") : "See the attached invoice.");
        return vars;
    }

    private Map<String, Object> base(OrgBillingProfile.BillTo seller, OrgBillingProfile.BillTo billTo, String orgName) {
        Map<String, Object> vars = new HashMap<>();
        EmailBrandVars bv = brandVars.getIfAvailable();
        if (bv != null) vars.putAll(bv.forOrg(null, "Braify"));
        vars.put("sellerName", esc(sellerName(seller)));
        vars.put("customerName", esc(billTo != null && billTo.getLegalName() != null ? billTo.getLegalName() : orgName));
        return vars;
    }

    /**
     * Sends to every address; the subject template's {{tokens}} are filled with the (unescaped)
     * plain-text values. @return null if all sent, else a short failure summary
     */
    private String deliver(List<String> recipients, String code, String defaultSubject, String defaultHtml, Map<String, Object> vars,
                           byte[] pdf, String fileName, String sellerName, String relatedId, String sentBy) {
        var tpl = templates.getObject().find(code);
        String subjectTpl = tpl.map(EmailTemplate::getSubject).filter(s -> !s.isBlank()).orElse(defaultSubject);
        String html = tpl.map(EmailTemplate::getHtmlContent).filter(s -> !s.isBlank()).orElse(defaultHtml);
        String subject = subjectTpl;
        for (Map.Entry<String, Object> e : vars.entrySet()) {
            subject = subject.replace("{{" + e.getKey() + "}}", HtmlUtils.htmlUnescape(String.valueOf(e.getValue())));
        }
        final String finalSubject = subject;
        // Every value here was escaped above (payment instructions carry <br/>), so mark them as
        // ready-made HTML — the dispatcher would otherwise escape them a second time.
        Map<String, Object> htmlVars = new java.util.HashMap<>();
        vars.forEach((k, v) -> htmlVars.put(k, v instanceof com.braify.config.infra.email.SafeHtml ? v : com.braify.config.infra.email.SafeHtml.of(String.valueOf(v))));
        List<String> failures = new ArrayList<>();
        if (recipients == null || recipients.isEmpty()) return "No billing email address";
        for (String to : recipients) {
            try {
                EmailLog spec = EmailLog.builder()
                        .category(EmailLog.Category.INVOICE)
                        .recipient(to)
                        .subject(finalSubject)
                        .senderName(sellerName)
                        .relatedType(EmailLog.RelatedType.INVOICE)
                        .relatedId(relatedId)
                        .createdBy(sentBy)
                        .build();
                emailLog.getObject().recorded(spec, () -> dispatcher.getObject().sendHtmlEmailWithAttachment(
                        null, to, finalSubject, html, htmlVars, pdf, fileName, sellerName));
            } catch (Exception e) {
                log.warn("Billing email ({}) to {} failed: {}", code, to, e.getMessage());
                failures.add(to + ": " + e.getMessage());
            }
        }
        if (failures.isEmpty()) return null;
        String s = String.join("; ", failures);
        return s.length() <= 500 ? s : s.substring(0, 499) + "…";
    }

    private static String sellerName(OrgBillingProfile.BillTo seller) {
        return seller != null && seller.getLegalName() != null ? seller.getLegalName() : "Braify";
    }

    private static String esc(String s) { return s == null ? "" : HtmlUtils.htmlEscape(s, "UTF-8"); }

    private static String date(String iso) {
        try { return LocalDate.parse(iso).format(D); } catch (Exception e) { return iso; }
    }

    // ── Templates ────────────────────────────────────────────────────────────

    private static final String SHELL_TOP = """
            <div style="background:#F1F5F9;padding:32px 12px;font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,Helvetica,Arial,sans-serif;">
              <div style="max-width:560px;margin:0 auto;background:#FFFFFF;border-radius:16px;overflow:hidden;border:1px solid #E2E8F0;">
                <div style="padding:22px 32px;border-bottom:1px solid #EEF2F6;">
                  <table role="presentation" cellpadding="0" cellspacing="0" border="0"><tr>
                    <td style="vertical-align:middle;padding-right:10px;">{{brandMark}}</td>
                    <td style="vertical-align:middle;font-size:15px;font-weight:700;color:#0F172A;">{{sellerName}}</td>
                  </tr></table>
                </div>
                <div style="padding:28px 32px;">
            """;
    private static final String PAY_BOX = """
                  <div style="background:#F8FAFC;border:1px solid #E2E8F0;border-radius:10px;padding:12px 14px;font-size:13px;color:#334155;">
                    <p style="margin:0 0 4px;font-size:11px;font-weight:700;color:#64748B;text-transform:uppercase;letter-spacing:0.06em;">How to pay</p>
                    {{paymentInstructions}}
                  </div>
            """;
    private static final String SHELL_BOTTOM = """
                  <p style="margin:18px 0 0;font-size:12px;color:#94A3B8;">Questions? Just reply to this email.</p>
                </div>
              </div>
            </div>
            """;

    static final String SUBJECT = "Invoice {{invoiceNumber}} from {{sellerName}} — {{total}} due {{dueDate}}";
    static final String HTML = SHELL_TOP + """
                  <p style="margin:0 0 6px;font-size:12px;font-weight:700;letter-spacing:0.08em;color:#64748B;text-transform:uppercase;">Invoice {{invoiceNumber}}</p>
                  <h1 style="margin:0 0 18px;font-size:22px;line-height:1.3;color:#0F172A;">{{total}} due {{dueDate}}</h1>
                  <p style="margin:0 0 16px;font-size:14px;color:#334155;">Hello {{customerName}}, please find attached your invoice for {{period}}.</p>
            """ + PAY_BOX + SHELL_BOTTOM;

    static final String REMINDER_SUBJECT = "Reminder: invoice {{invoiceNumber}} — {{balance}} due {{dueDate}}";
    static final String REMINDER_HTML = SHELL_TOP + """
                  <p style="margin:0 0 6px;font-size:12px;font-weight:700;letter-spacing:0.08em;color:#B45309;text-transform:uppercase;">Payment reminder · {{invoiceNumber}}</p>
                  <h1 style="margin:0 0 18px;font-size:22px;line-height:1.3;color:#0F172A;">{{headline}}</h1>
                  <p style="margin:0 0 16px;font-size:14px;color:#334155;">Hello {{customerName}}, our records show <b>{{balance}}</b> outstanding on invoice {{invoiceNumber}} for {{period}} (total {{total}}). The invoice is attached. If you've already paid, thank you — please ignore this reminder.</p>
            """ + PAY_BOX + SHELL_BOTTOM;

    static final String CN_SUBJECT = "Credit note {{creditNoteNumber}} for invoice {{invoiceNumber}} — {{sellerName}}";
    static final String CN_HTML = SHELL_TOP + """
                  <p style="margin:0 0 6px;font-size:12px;font-weight:700;letter-spacing:0.08em;color:#64748B;text-transform:uppercase;">Credit note {{creditNoteNumber}}</p>
                  <h1 style="margin:0 0 18px;font-size:22px;line-height:1.3;color:#0F172A;">Invoice {{invoiceNumber}} has been cancelled</h1>
                  <p style="margin:0 0 16px;font-size:14px;color:#334155;">Hello {{customerName}}, invoice {{invoiceNumber}} has been cancelled with the attached credit note for {{total}}. Reason: {{reason}}. You don't need to pay it; a corrected invoice may follow.</p>
            """ + SHELL_BOTTOM;

    @Override
    public List<InternalTemplateSeed> internalTemplateSeeds() {
        return List.of(
                new InternalTemplateSeed(InternalTemplateCodes.INVOICE_ISSUED, "System — Invoicing: Invoice issued", SUBJECT, HTML,
                        List.of("brandMark", "sellerName", "customerName", "invoiceNumber", "period", "total", "dueDate", "paymentInstructions")),
                new InternalTemplateSeed(InternalTemplateCodes.INVOICE_REMINDER, "System — Invoicing: Payment reminder", REMINDER_SUBJECT, REMINDER_HTML,
                        List.of("brandMark", "sellerName", "customerName", "invoiceNumber", "period", "total", "balance", "dueDate", "headline", "paymentInstructions")),
                new InternalTemplateSeed(InternalTemplateCodes.CREDIT_NOTE_ISSUED, "System — Invoicing: Credit note", CN_SUBJECT, CN_HTML,
                        List.of("brandMark", "sellerName", "customerName", "creditNoteNumber", "invoiceNumber", "total", "reason")));
    }
}
