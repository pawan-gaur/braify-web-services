package com.braify.feature.audit.service;

import com.braify.feature.audit.model.AuditLog;
import org.bson.Document;
import org.bson.RawBsonDocument;
import org.bson.codecs.DecoderContext;
import org.bson.codecs.DocumentCodec;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.convert.MappingMongoConverter;
import org.springframework.data.mongodb.core.convert.MongoCustomConversions;
import org.springframework.data.mongodb.core.convert.NoOpDbRefResolver;
import org.springframework.data.mongodb.core.mapping.MongoMappingContext;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Writes an audit entry the way production does (stamp, hash) and reads it back through Spring
 * Data's real {@link MappingMongoConverter} and a BSON encode/decode — the path the nightly
 * integrity check sees. The hash must survive it.
 */
class AuditHashRoundTripTest {

    private static MappingMongoConverter converter;

    @BeforeAll
    static void setUp() {
        MongoCustomConversions conversions = new MongoCustomConversions(List.of());
        MongoMappingContext ctx = new MongoMappingContext();
        ctx.setSimpleTypeHolder(conversions.getSimpleTypeHolder());
        ctx.setAutoIndexCreation(false);
        ctx.afterPropertiesSet();
        converter = new MappingMongoConverter(NoOpDbRefResolver.INSTANCE, ctx);
        converter.setCustomConversions(conversions);
        converter.afterPropertiesSet();
    }

    @Test
    void timestampIsNotOverwrittenByMongoAuditing() throws Exception {
        var field = AuditLog.class.getDeclaredField("timestamp");
        assertThat(field.isAnnotationPresent(CreatedDate.class)).isFalse();
        assertThat(field.isAnnotationPresent(LastModifiedDate.class)).isFalse();
    }

    @Test
    void hashSurvivesMongoWriteAndRead() {
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("plan", Map.of("from", "FREE", "to", "PROFESSIONAL"));
        changes.put("expiresAt", LocalDateTime.of(2027, 1, 31, 10, 15, 30, 123_456_789));
        changes.put("count", 3);
        changes.put("action", AuditLog.Action.UPDATED);

        AuditLog entry = AuditLog.builder()
                .templateId("res-1").templateName("Acme")
                .action(AuditLog.Action.SUBSCRIPTION_CHANGED).resourceType(AuditLog.ResourceType.ORGANIZATION)
                .performedBy("a@example.com").performedByUserId("u1").performedByRole("PLATFORM_ADMIN")
                .organizationId("org1").changes(changes)
                .severity(AuditLog.Severity.WARNING).outcome(AuditLog.Outcome.SUCCESS)
                .ipAddress("203.0.113.9").userAgent("JUnit").sessionId("s1")
                .build();
        // as finalizeAndSave does
        entry.setTimestamp(AuditLogService.chainTimestamp(LocalDateTime.of(2026, 11, 28, 3, 10, 0, 707_123_456), null));
        entry.setPreviousHash("prev");
        entry.setHashVersion(AuditLogService.HASH_VERSION);
        entry.setIntegrityHash(AuditLogService.computeHash(entry));

        Document written = new Document();
        converter.write(entry, written);
        Document fromWire = new DocumentCodec().decode(
                new RawBsonDocument(written, new DocumentCodec()).asBsonReader(), DecoderContext.builder().build());
        AuditLog read = converter.read(AuditLog.class, fromWire);

        assertThat(read.getTimestamp()).isEqualTo(entry.getTimestamp());
        assertThat(AuditLogService.changesJson(read.getChanges())).isEqualTo(AuditLogService.changesJson(entry.getChanges()));
        assertThat(AuditLogService.computeHash(read)).isEqualTo(entry.getIntegrityHash());
    }
}
