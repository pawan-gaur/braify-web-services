package com.braify.feature.audit.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.repository.AuditLogRepository;
import com.braify.feature.user.repository.AppUserRepository;
import com.mongodb.client.result.UpdateResult;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** The chain head lives in the database so several app processes can't fork the chain. */
class AuditChainHeadTest {

    MongoTemplate mongo;
    AuditLogRepository repo;
    AuditLogService svc;
    List<AuditLog> saved = new ArrayList<>();

    static final String H = AuditLogService.CHAIN_HEAD_COLLECTION;

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        repo = mock(AuditLogRepository.class);
        svc = new AuditLogService(repo, mock(AppUserRepository.class), mongo);
        when(repo.save(any(AuditLog.class))).thenAnswer(i -> { saved.add(i.getArgument(0)); return i.getArgument(0); });
    }

    static UpdateResult modified(long n) { return UpdateResult.acknowledged(n, n, null); }

    void head(String hash, long ts) {
        when(mongo.findById(AuditLogService.CHAIN_HEAD_ID, Document.class, H)).thenReturn(new Document("hash", hash).append("ts", ts));
    }

    @Test void linksToTheHeadInTheDatabaseAndAdvancesIt() {
        head("abc", 1_700_000_000_000L);
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(H))).thenReturn(modified(1));
        svc.log("t1", "Tpl", AuditLog.Action.UPDATED, AuditLog.ResourceType.TEMPLATE, 1, Map.of(), "a@x.com");
        assertThat(saved).singleElement().satisfies(e -> {
            assertThat(e.getPreviousHash()).isEqualTo("abc");
            assertThat(e.getHashVersion()).isEqualTo(AuditLogService.HASH_VERSION);
        });
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("abc")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains(saved.get(0).getIntegrityHash())), eq(H));
    }

    @Test void anotherWriterAdvancedTheHead_relinksToTheNewHead() {
        when(mongo.findById(AuditLogService.CHAIN_HEAD_ID, Document.class, H))
                .thenReturn(new Document("hash", "old").append("ts", 1_700_000_000_000L))
                .thenReturn(new Document("hash", "fromOtherServer").append("ts", 1_700_000_000_500L));
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(H))).thenReturn(modified(0), modified(1));
        svc.log("t1", "Tpl", AuditLog.Action.UPDATED, AuditLog.ResourceType.TEMPLATE, 1, Map.of(), "a@x.com");
        assertThat(saved).singleElement().satisfies(e -> assertThat(e.getPreviousHash()).isEqualTo("fromOtherServer"));
    }

    @Test void seedsTheHeadFromTheNewestEntryOnce() {
        when(mongo.findById(AuditLogService.CHAIN_HEAD_ID, Document.class, H))
                .thenReturn(null).thenReturn(new Document("hash", "newest").append("ts", 5L));
        AuditLog top = new AuditLog();
        top.setIntegrityHash("newest");
        top.setTimestamp(java.time.LocalDateTime.now());
        when(repo.findTopByHashVersionOrderByTimestampDescIdDesc(AuditLogService.HASH_VERSION)).thenReturn(Optional.of(top));
        assertThat(svc.readChainHead().hash()).isEqualTo("newest");
        verify(mongo).upsert(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("$setOnInsert")), eq(H));
    }

    @Test void failedSaveRollsTheHeadBack() {
        head("abc", 1L);
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(H))).thenReturn(modified(1));
        when(repo.save(any(AuditLog.class))).thenThrow(new RuntimeException("db down"));
        assertThatThrownBy(() -> svc.log("t1", "Tpl", AuditLog.Action.UPDATED, AuditLog.ResourceType.TEMPLATE, 1, Map.of(), "a@x.com"));
        verify(mongo).updateFirst(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("hash=abc")), eq(H));
    }
}
