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

    @Test
    void completionOnlyWhenOpenAndNobodyIsUnsigned() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        updates.completeIfAllSigned("d1", LocalDateTime.now());
        verify(mongo).findAndModify(q.capture(), u.capture(), any(FindAndModifyOptions.class), eq(ESignDocument.class));

        Document query = q.getValue().getQueryObject();
        assertThat(query.get("_id")).isEqualTo("d1");
        assertThat(((Document) query.get("status")).get("$in")).isEqualTo(ESignDocUpdates.SIGNING_OPEN);
        Document notClause = (Document) ((Document) query.get("signatories")).get("$not");
        Document elem = (Document) notClause.get("$elemMatch");
        assertThat(((Document) elem.get("status")).get("$ne")).isEqualTo(ESignDocument.SignatoryStatus.SIGNED);
        assertThat(((Document) u.getValue().getUpdateObject().get("$set")).get("status")).isEqualTo(ESignDocument.Status.SIGNED);
    }

    @Test
    void signingTouchesOnlyThatSignatory() {
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        ArgumentCaptor<Update> u = ArgumentCaptor.forClass(Update.class);
        updates.markSigned("d1", "s2", LocalDateTime.now());
        verify(mongo).updateFirst(q.capture(), u.capture(), eq(ESignDocument.class));
        assertThat(q.getValue().getQueryObject().get("signatories.id")).isEqualTo("s2");
        Document set = (Document) u.getValue().getUpdateObject().get("$set");
        assertThat(set.keySet()).containsExactlyInAnyOrder("signatories.$.status", "signatories.$.signedAt", "updatedAt");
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
