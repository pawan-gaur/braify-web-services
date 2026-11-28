package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.UsageDay;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UsageLedgerTest {

    MongoTemplate mongo;
    UsageLedger ledger;

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        ledger = new UsageLedger(mongo);
    }

    @Test void mirrorsQuotaCountersIntoTodaysRow() {
        ledger.recordQuotaIncrement("org1", "docsGenerated", 1);
        verify(mongo).upsert(argThat((Query q) -> q.toString().contains("org1") && q.toString().contains(LocalDate.now().toString())),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("pdfs=1")), eq(UsageDay.class));
    }

    @Test void ignoresUnknownFieldsAndNoOrg() {
        ledger.recordQuotaIncrement("org1", "storageMb", 1);
        ledger.recordQuotaIncrement(null, "smsSent", 1);
        verifyNoInteractions(mongo);
    }

    @Test void refundNeverGoesBelowZero() {
        ledger.recordQuotaIncrement("org1", "smsSent", -1);
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("\"sms\" : { \"$gte\" : 1}")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("sms=-1")), eq(UsageDay.class));
        verify(mongo, never()).upsert(any(Query.class), any(UpdateDefinition.class), eq(UsageDay.class));
    }

    @Test void raceOnFirstWriteFallsBackToUpdate() {
        when(mongo.upsert(any(Query.class), any(UpdateDefinition.class), eq(UsageDay.class))).thenThrow(new DuplicateKeyException("dup"));
        ledger.recordQuotaIncrement("org1", "apiCalls", 1);
        verify(mongo).updateFirst(any(Query.class), any(UpdateDefinition.class), eq(UsageDay.class));
    }

    @Test void failuresNeverEscape() {
        when(mongo.upsert(any(Query.class), any(UpdateDefinition.class), eq(UsageDay.class))).thenThrow(new RuntimeException("db down"));
        ledger.recordQuotaIncrement("org1", "esignSent", 1);
        ledger.recordPeaks("org1", LocalDate.now(), 5, 100);
    }

    @Test void peaksUseMax() {
        ledger.recordPeaks("org1", LocalDate.of(2026, 12, 1), 7, 2048);
        verify(mongo).upsert(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("$max")
                && u.getUpdateObject().toString().contains("peakUsers=7")), eq(UsageDay.class));
    }

    @Test void startDateIsTomorrowAndRead() {
        ledger.markStart();
        verify(mongo).upsert(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString()
                .contains(LocalDate.now().plusDays(1).toString())), eq(UsageLedger.META));
        when(mongo.findById("ledger", Document.class, UsageLedger.META)).thenReturn(new Document("startedOn", "2026-12-01"));
        assertThat(ledger.startedOn()).isEqualTo(LocalDate.of(2026, 12, 1));
    }
}
