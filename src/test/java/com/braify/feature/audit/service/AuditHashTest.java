package com.braify.feature.audit.service;

import com.braify.feature.audit.model.AuditLog;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AuditHashTest {

    @Test
    void chainTimestampIsMillisecondPrecisionAndNeverGoesBack() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 28, 2, 30, 0, 707_123_456);
        assertThat(AuditLogService.chainTimestamp(now, null))
                .isEqualTo(LocalDateTime.of(2026, 11, 28, 2, 30, 0, 707_000_000));
        LocalDateTime later = now.plusSeconds(5).truncatedTo(ChronoUnit.MILLIS);
        assertThat(AuditLogService.chainTimestamp(now, later)).isEqualTo(later.plusNanos(1_000_000));   // strictly after
        LocalDateTime same = now.truncatedTo(ChronoUnit.MILLIS);
        assertThat(AuditLogService.chainTimestamp(now, same)).isEqualTo(same.plusNanos(1_000_000));     // no ties
    }

    /** The bug: Mongo keeps milliseconds only, so a hash over a microsecond timestamp never re-verifies. */
    @Test
    void hashSurvivesTheMongoMillisecondRoundTrip() {
        LocalDateTime written = AuditLogService.chainTimestamp(LocalDateTime.of(2026, 11, 28, 2, 30, 0, 707_123_456), null);
        AuditLog atWrite = entry(written);
        String hash = AuditLogService.computeHash(atWrite);

        AuditLog afterRead = entry(written.truncatedTo(ChronoUnit.MILLIS));   // what Mongo hands back
        assertThat(AuditLogService.computeHash(afterRead)).isEqualTo(hash);

        AuditLog microsecond = entry(LocalDateTime.of(2026, 11, 28, 2, 30, 0, 707_123_456));
        assertThat(AuditLogService.computeHash(microsecond)).isNotEqualTo(hash);  // the old v2 behaviour
    }

    private static AuditLog entry(LocalDateTime ts) {
        return AuditLog.builder()
                .templateId("res-1").templateName("Invoice")
                .action(AuditLog.Action.UPDATED).resourceType(AuditLog.ResourceType.TEMPLATE)
                .performedBy("a@example.com").organizationId("org1")
                .changes(Map.of("name", Map.of("from", "A", "to", "B")))
                .timestamp(ts).previousHash("abc")
                .build();
    }
}
