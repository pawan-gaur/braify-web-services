package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.Invoice;
import lombok.RequiredArgsConstructor;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.DateOperators;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.Map;

/**
 * Usage breakdown behind an invoice: sheet 1 = the invoice lines, sheet 2 = one row per day.
 * Days before the daily ledger started only have the figures that were recorded per event then
 * (emails, e-sign, API calls); PDFs, SMS and peaks show "—".
 */
@Component
@RequiredArgsConstructor
public class InvoiceExcelExporter {

    private final MongoTemplate mongo;
    private final UsageLedger ledger;

    public static String fileName(Invoice inv) {
        String base = inv.getNumber() != null ? inv.getNumber() : "draft-" + inv.getOrgName() + "-" + inv.getPeriodFrom();
        return base.replaceAll("[^A-Za-z0-9._-]+", "-") + "-usage.xlsx";
    }

    public byte[] export(Invoice inv) {
        LocalDate from = LocalDate.parse(inv.getPeriodFrom()), to = LocalDate.parse(inv.getPeriodTo());
        try (Workbook wb = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            CellStyle bold = wb.createCellStyle();
            Font f = wb.createFont();
            f.setBold(true);
            bold.setFont(f);

            Sheet s1 = wb.createSheet("Invoice");
            int r = 0;
            r = kv(s1, r, "Invoice", inv.getNumber() != null ? inv.getNumber() : "DRAFT", bold);
            r = kv(s1, r, "Organisation", inv.getOrgName(), bold);
            r = kv(s1, r, "Period", inv.getPeriodFrom() + " to " + inv.getPeriodTo(), bold);
            r = kv(s1, r, "Currency", inv.getCurrency(), bold);
            r++;
            header(s1.createRow(r++), bold, "Description", "Quantity", "Included", "Charged", "Unit", "Unit price", "Amount", "Estimated", "Note");
            for (Invoice.Line l : inv.getLines()) {
                Row row = s1.createRow(r++);
                int c = 0;
                row.createCell(c++).setCellValue(l.getDescription());
                num(row, c++, l.getQuantity());
                num(row, c++, l.getIncluded());
                num(row, c++, l.getBillable());
                row.createCell(c++).setCellValue(l.getUnit() != null ? l.getUnit() : "");
                num(row, c++, l.getUnitPrice());
                num(row, c++, l.getAmount());
                row.createCell(c++).setCellValue(l.isEstimated() ? "yes" : "");
                row.createCell(c).setCellValue(l.getNote() != null ? l.getNote() : "");
            }
            r++;
            Row st = s1.createRow(r++); st.createCell(5).setCellValue("Subtotal"); num(st, 6, inv.getSubtotal());
            for (Invoice.TaxLine t : inv.getTaxes()) {
                Row tr = s1.createRow(r++);
                tr.createCell(5).setCellValue(t.getName() + " " + t.getRatePercent().stripTrailingZeros().toPlainString() + "%");
                num(tr, 6, t.getAmount());
            }
            Row tot = s1.createRow(r); Cell tl = tot.createCell(5); tl.setCellValue("Total"); tl.setCellStyle(bold); num(tot, 6, inv.getTotal());
            for (int i = 0; i < 9; i++) s1.autoSizeColumn(i);

            Sheet s2 = wb.createSheet("Daily usage");
            header(s2.createRow(0), bold, "Date (UTC)", "Emails sent", "E-sign documents", "PDFs generated", "SMS sent",
                    "API calls", "Peak active users", "Peak storage (MB)", "Source");
            LocalDate start = ledger.startedOn();
            Map<String, Document> days = ledgerDays(inv.getOrgId(), from, to);
            Map<String, Long> emails = perDay("email_logs", "createdAt",
                    Criteria.where("status").is("SENT").and("orgId").is(inv.getOrgId()), from, to);
            Map<String, Long> esign = perDay("esign_documents", "sentAt", Criteria.where("orgId").is(inv.getOrgId()), from, to);
            Map<String, Long> api = perDay("api_key_usage_logs", "calledAt", Criteria.where("orgId").is(inv.getOrgId()), from, to);
            int i = 1;
            for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
                String k = d.toString();
                boolean exact = start != null && !d.isBefore(start);
                Document day = days.get(k);
                Row row = s2.createRow(i++);
                row.createCell(0).setCellValue(k);
                row.createCell(1).setCellValue(emails.getOrDefault(k, 0L));
                if (exact) {
                    row.createCell(2).setCellValue(longOf(day, "esign"));
                    row.createCell(3).setCellValue(longOf(day, "pdfs"));
                    row.createCell(4).setCellValue(longOf(day, "sms"));
                    row.createCell(5).setCellValue(longOf(day, "apiCalls"));
                    row.createCell(6).setCellValue(longOf(day, "peakUsers"));
                    row.createCell(7).setCellValue(longOf(day, "peakStorageMb"));
                    row.createCell(8).setCellValue("Daily ledger");
                } else {
                    row.createCell(2).setCellValue(esign.getOrDefault(k, 0L));
                    row.createCell(3).setCellValue("—");
                    row.createCell(4).setCellValue("—");
                    row.createCell(5).setCellValue(api.getOrDefault(k, 0L));
                    row.createCell(6).setCellValue("—");
                    row.createCell(7).setCellValue("—");
                    row.createCell(8).setCellValue("Before daily recording (PDFs, SMS and peaks only as monthly totals)");
                }
            }
            for (int c = 0; c < 9; c++) s2.autoSizeColumn(c);
            wb.write(out);
            return out.toByteArray();
        } catch (Exception e) {
            throw new IllegalStateException("Could not create the usage spreadsheet: " + e.getMessage(), e);
        }
    }

    private Map<String, Document> ledgerDays(String orgId, LocalDate from, LocalDate to) {
        Map<String, Document> m = new HashMap<>();
        var q = org.springframework.data.mongodb.core.query.Query.query(Criteria.where("orgId").is(orgId)
                .and("day").gte(from.toString()).lte(to.toString()));
        for (Document d : mongo.find(q, Document.class, "org_usage_daily")) m.put(d.getString("day"), d);
        return m;
    }

    private Map<String, Long> perDay(String collection, String dateField, Criteria filter, LocalDate from, LocalDate to) {
        Map<String, Long> m = new HashMap<>();
        var agg = Aggregation.newAggregation(
                Aggregation.match(filter.and(dateField).gte(from.atStartOfDay()).lt(to.plusDays(1).atStartOfDay())),
                Aggregation.project().and(DateOperators.DateToString.dateOf(dateField).toString("%Y-%m-%d")).as("d"),
                Aggregation.group("d").count().as("n"));
        for (Document d : mongo.aggregate(agg, collection, Document.class).getMappedResults()) {
            if (d.get("_id") != null && d.get("n") instanceof Number n) m.put(d.get("_id").toString(), n.longValue());
        }
        return m;
    }

    private static long longOf(Document d, String k) {
        return d != null && d.get(k) instanceof Number n ? n.longValue() : 0L;
    }

    private static int kv(Sheet s, int r, String k, String v, CellStyle bold) {
        Row row = s.createRow(r);
        Cell c = row.createCell(0);
        c.setCellValue(k);
        c.setCellStyle(bold);
        row.createCell(1).setCellValue(v != null ? v : "");
        return r + 1;
    }

    private static void header(Row row, CellStyle bold, String... names) {
        for (int i = 0; i < names.length; i++) {
            Cell c = row.createCell(i);
            c.setCellValue(names[i]);
            c.setCellStyle(bold);
        }
    }

    private static void num(Row row, int col, BigDecimal v) {
        if (v == null) return;
        row.createCell(col).setCellValue(v.doubleValue());
    }
}
