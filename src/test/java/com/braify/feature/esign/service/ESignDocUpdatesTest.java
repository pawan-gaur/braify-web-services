package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** Pins the shape of the atomic writes that keep concurrent signers from overwriting each other. */
class ESignDocUpdatesTest {

    private final MongoTemplate mongo = mock(MongoTemplate.class);
    private final ESignDocUpdates updates = new ESignDocUpdates(mongo);

    private static com.mongodb.client.result.UpdateResult modified(long n) {
        return com.mongodb.client.result.UpdateResult.acknowledged(n, n, null);
    }

    @Test
    void completionIgnoresRemovedSignersAndNeedsOneRealSignature() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        updates.completeIfAllSigned("d1", LocalDateTime.now());
        verify(mongo).findAndModify(q.capture(), u.capture(), any(FindAndModifyOptions.class), eq(ESignDocument.class));

        String query = q.getValue().getQueryObject().toString();
        assertThat(query).contains("_id=d1").contains("$in=" + ESignDocUpdates.SIGNING_OPEN);
        // nobody left who is neither SIGNED nor REMOVED …
        assertThat(query).contains("$not=Document{{$elemMatch=Document{{status=Document{{$nin=[SIGNED, REMOVED]}}}}}}");
        // … and at least one real signature (or a legacy document without a signatories array)
        assertThat(query).contains("$elemMatch=Document{{status=SIGNED}}").contains("$exists=false");
        assertThat(((Document) u.getValue().getUpdateObject().get("$set")).get("status")).isEqualTo(ESignDocument.Status.SIGNED);
    }

    @Test
    void signingTouchesOnlyThatSignatoryAndLosesToARemoval() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ESignDocument.class))).thenReturn(modified(0));
        assertThat(updates.markSigned("d1", "s2", LocalDateTime.now())).isFalse();   // removed meanwhile
        verify(mongo).updateFirst(q.capture(), u.capture(), eq(ESignDocument.class));
        assertThat(q.getValue().getQueryObject().toString()).contains("id=s2").contains("status=Document{{$ne=REMOVED}}");
        Document set = (Document) u.getValue().getUpdateObject().get("$set");
        assertThat(set.keySet()).containsExactlyInAnyOrder("signatories.$.status", "signatories.$.signedAt", "updatedAt");
    }

    @Test
    void removalOnlyForAnUnsignedSignerOnAnOpenDocument() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ESignDocument.class))).thenReturn(modified(1));
        assertThat(updates.removeSignatory("d1", "s2", "a@b.com", "wrong person", LocalDateTime.now())).isTrue();
        verify(mongo).updateFirst(q.capture(), u.capture(), eq(ESignDocument.class));
        String query = q.getValue().getQueryObject().toString();
        assertThat(query).contains("$in=" + ESignDocUpdates.SIGNING_OPEN).contains("id=s2")
                .contains("$in=[PENDING, VIEWED, null]");
        Document set = (Document) u.getValue().getUpdateObject().get("$set");
        assertThat(set.get("signatories.$.status")).isEqualTo(ESignDocument.SignatoryStatus.REMOVED);
        assertThat(set).containsEntry("signatories.$.removedReason", "wrong person").containsEntry("signatories.$.tokenJti", null);
    }

    @Test
    void restoreOnlyFromRemoved() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ESignDocument.class))).thenReturn(modified(1));
        updates.restoreSignatory("d1", "s2");
        verify(mongo).updateFirst(q.capture(), any(Update.class), eq(ESignDocument.class));
        assertThat(q.getValue().getQueryObject().toString()).contains("status=REMOVED").contains("id=s2");
    }

    @Test
    void completionNeverOverwritesAFinishedOrCancelledDocument() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        when(mongo.updateFirst(any(Query.class), any(Update.class), eq(ESignDocument.class)))
                .thenReturn(com.mongodb.client.result.UpdateResult.acknowledged(0, 0L, null));
        assertThat(updates.markCompleted("d1", "f1", "h", LocalDateTime.now())).isFalse();
        verify(mongo).updateFirst(q.capture(), any(Update.class), eq(ESignDocument.class));
        assertThat(q.getValue().getQueryObject().get("status")).isEqualTo(ESignDocument.Status.SIGNED);
    }

    @Test
    void attachmentsArePushedNotRewritten() {
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        updates.addAttachment("d1", ESignDocument.ClientAttachment.builder().id("a1").build());
        verify(mongo).updateFirst(any(Query.class), u.capture(), eq(ESignDocument.class));
        assertThat(u.getValue().getUpdateObject()).containsKey("$push");
        assertThat((Document) u.getValue().getUpdateObject().get("$set")).doesNotContainKey("clientAttachments");
    }

    @Test
    void openStatusesExcludeFinalOnes() {
        assertThat(ESignDocUpdates.SIGNING_OPEN).doesNotContain(ESignDocument.Status.SIGNED,
                ESignDocument.Status.COMPLETED, ESignDocument.Status.CANCELLED, ESignDocument.Status.EXPIRED);
        assertThat(List.copyOf(ESignDocUpdates.SIGNING_OPEN)).hasSize(3);
    }
}
