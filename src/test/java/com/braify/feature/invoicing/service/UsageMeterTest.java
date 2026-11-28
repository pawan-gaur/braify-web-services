package com.braify.feature.invoicing.service;

import com.braify.feature.emaillog.service.EmailCounts;
import com.braify.feature.fileupload.repository.OrgFileUsageRepository;
import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.quota.model.OrgUsage;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.aggregation.AggregationResults;
import org.springframework.data.mongodb.core.query.Query;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UsageMeterTest {

    MongoTemplate mongo;
    UsageLedger ledger;
    EmailCounts emailCounts;
    OrgFileUsageRepository files;
    UsageMeter meter;

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        ledger = mock(UsageLedger.class);
        emailCounts = mock(EmailCounts.class);
        files = mock(OrgFileUsageRepository.class);
        meter = new UsageMeter(mongo, ledger, emailCounts, files);
        when(mongo.aggregate(any(Aggregation.class), anyString(), eq(Document.class)))
                .thenReturn(new AggregationResults<>(List.of(), new Document()));
    }

    void monthly(int year, int month, long pdfs) {
        OrgUsage u = new OrgUsage();
        u.setDocsGenerated(pdfs);
        when(mongo.findOne(argThat((Query q) -> q != null && q.toString().contains("\"month\" : " + month)
                && q.toString().contains("\"year\" : " + year)), eq(OrgUsage.class))).thenReturn(u);
    }

    @Test void wholeMonthBeforeLedgerIsExact() {
        monthly(2026, 10, 310);
        UsageMeter.Legacy l = meter.legacyMonthly("org1", new UsageMeter.Range(LocalDate.of(2026, 10, 1), LocalDate.of(2026, 10, 31)),
                "pdfs", "docsGenerated", LocalDate.of(2026, 12, 1));
        assertThat(l.value()).isEqualTo(310);
        assertThat(l.estimated()).isFalse();
    }

    @Test void partialMonthIsProratedByDaysAndEstimated() {
        monthly(2026, 10, 310);   // 10 a day
        UsageMeter.Legacy l = meter.legacyMonthly("org1", new UsageMeter.Range(LocalDate.of(2026, 10, 15), LocalDate.of(2026, 10, 31)),
                "pdfs", "docsGenerated", LocalDate.of(2026, 12, 1));
        assertThat(l.value()).isEqualTo(170);
        assertThat(l.estimated()).isTrue();
    }

    @Test void spanningTwoMonths() {
        monthly(2026, 9, 300);    // 30 days → 10/day
        monthly(2026, 10, 620);   // 31 days → 20/day
        UsageMeter.Legacy l = meter.legacyMonthly("org1", new UsageMeter.Range(LocalDate.of(2026, 9, 21), LocalDate.of(2026, 10, 10)),
                "pdfs", "docsGenerated", LocalDate.of(2026, 12, 1));
        assertThat(l.value()).isEqualTo(100 + 200);
    }

    @Test void ledgerStartMonthOnlySpreadsWhatTheLedgerDoesntHold() {
        // Ledger started 21 Dec; Dec total 500 of which the ledger holds 200 (21–31) → 300 over the 20 pre-ledger days.
        monthly(2026, 12, 500);
        when(mongo.aggregate(argThat((Aggregation a) -> a.toString().contains("2026-12-21") && a.toString().contains("2026-12-31")),
                eq("org_usage_daily"), eq(Document.class)))
                .thenReturn(new AggregationResults<>(List.of(new Document("n", 200L)), new Document()));
        UsageMeter.Legacy l = meter.legacyMonthly("org1", new UsageMeter.Range(LocalDate.of(2026, 12, 11), LocalDate.of(2026, 12, 20)),
                "pdfs", "docsGenerated", LocalDate.of(2026, 12, 21));
        assertThat(l.value()).isEqualTo(150);   // 300 × 10/20
        assertThat(l.estimated()).isTrue();
    }

    @Test void periodValidation() {
        LocalDate today = LocalDate.now();
        assertThatThrownBy(() -> UsageMeter.validate(today, today.minusDays(1))).hasMessageContaining("before");
        assertThatThrownBy(() -> UsageMeter.validate(today, today.plusDays(1))).hasMessageContaining("future");
        assertThatThrownBy(() -> UsageMeter.validate(today.minusDays(400), today)).hasMessageContaining("366");
        UsageMeter.validate(today.withDayOfMonth(1), today);
    }

    @Test void fullyInLedgerIsExactForCountersAndPeaks() {
        LocalDate start = LocalDate.now().minusDays(40);
        when(ledger.startedOn()).thenReturn(start);
        when(emailCounts.firstLogAt()).thenReturn(LocalDateTime.of(2026, 8, 9, 10, 0));
        when(mongo.count(any(Query.class), eq("email_logs"))).thenReturn(1394L);
        when(mongo.aggregate(any(Aggregation.class), eq("org_usage_daily"), eq(Document.class)))
                .thenReturn(new AggregationResults<>(List.of(new Document("n", 3072L).append("rows", 30)), new Document()));

        Map<BillingMetric, UsageMeter.Measure> m = byMetric(meter.measure("org1", LocalDate.now().minusDays(29), LocalDate.now()));
        assertThat(m.get(BillingMetric.EMAILS).quantity()).isEqualByComparingTo("1394");
        assertThat(m.get(BillingMetric.EMAILS).estimated()).isFalse();
        assertThat(m.get(BillingMetric.PDFS).estimated()).isFalse();
        assertThat(m.get(BillingMetric.STORAGE_GB).quantity()).isEqualByComparingTo("3.00");   // 3072 MB peak
        assertThat(m.get(BillingMetric.STORAGE_GB).estimated()).isFalse();
        assertThat(m).hasSize(BillingMetric.values().length);
        verifyNoInteractions(files);   // no fallback to today's value
    }

    @Test void beforeTheLedgerPeaksUseTodaysValueAndAreEstimated() {
        when(ledger.startedOn()).thenReturn(LocalDate.now());
        when(emailCounts.firstLogAt()).thenReturn(LocalDateTime.of(2026, 8, 9, 10, 0));
        when(files.sumActiveMb("org1")).thenReturn(1500.2);
        when(mongo.count(any(Query.class), eq("users"))).thenReturn(12L);
        Map<BillingMetric, UsageMeter.Measure> m = byMetric(meter.measure("org1", LocalDate.now().minusDays(10), LocalDate.now().minusDays(5)));
        assertThat(m.get(BillingMetric.USERS).quantity()).isEqualByComparingTo("12");
        assertThat(m.get(BillingMetric.USERS).estimated()).isTrue();
        assertThat(m.get(BillingMetric.STORAGE_GB).quantity()).isEqualByComparingTo("1.47");   // 1501 MB → 1.47 GB (rounded up)
    }

    @Test void emailsBeforeLoggingBeganAreFlagged() {
        when(emailCounts.firstLogAt()).thenReturn(LocalDateTime.now().minusDays(5));
        Map<BillingMetric, UsageMeter.Measure> m = byMetric(meter.measure("org1", LocalDate.now().minusDays(20), LocalDate.now()));
        assertThat(m.get(BillingMetric.EMAILS).estimated()).isTrue();
        assertThat(m.get(BillingMetric.EMAILS).note()).contains("not recorded");
    }

    static Map<BillingMetric, UsageMeter.Measure> byMetric(List<UsageMeter.Measure> l) {
        return l.stream().collect(java.util.stream.Collectors.toMap(UsageMeter.Measure::metric, x -> x));
    }
}
