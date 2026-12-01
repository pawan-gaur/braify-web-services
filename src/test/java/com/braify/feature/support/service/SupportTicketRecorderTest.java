package com.braify.feature.support.service;

import com.braify.feature.esign.service.ESignTokenService;
import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicket.Status;
import com.braify.feature.support.model.SupportTicketOccurrence;
import com.braify.feature.support.model.SupportTicketOccurrence.ActorType;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class SupportTicketRecorderTest {

    MongoTemplate mongo;
    ESignTokenService tokens;
    SupportTicketAlerts alerts;
    SupportTicketRecorder recorder;

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        tokens = mock(ESignTokenService.class);
        alerts = mock(SupportTicketAlerts.class);
        ObjectProvider<ESignTokenService> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(tokens);
        recorder = new SupportTicketRecorder(mongo, provider, alerts);
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class),
                eq(Document.class), eq("support_ticket_counters"))).thenReturn(new Document("seq", 5L));
        when(mongo.insert(any(SupportTicket.class))).thenAnswer(inv -> {
            SupportTicket t = inv.getArgument(0);
            t.setId("t1");
            return t;
        });
    }

    static ErrorEvent userEvent(String ref) {
        return new ErrorEvent(ref, LocalDateTime.of(2026, 11, 28, 10, 0), SupportTicket.Kind.REQUEST,
                new IllegalStateException("boom"), "POST", "/api/esign/documents/{id}/send", 500,
                "E-Sign — Creator", "Send document", null,
                ActorType.USER, "u1", "jane@acme.com", "Jane Doe", "ADMIN", "org1", null, null, null, null);
    }

    /** Stubs the two ticket lookups: [0] reopen-a-resolved-one, [1] count-on-existing. */
    void ticketLookups(SupportTicket reopened, SupportTicket existing) {
        when(mongo.findAndModify(argThat((Query q) -> q != null && q.toString().contains("RESOLVED") && !q.toString().contains("$ne")),
                any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class))).thenReturn(reopened);
        when(mongo.findAndModify(argThat((Query q) -> q != null && q.toString().contains("$ne")),
                any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class))).thenReturn(existing);
    }

    /** Everything passed to mongo.insert(..) of the given type. */
    <T> List<T> inserted(Class<T> type) {
        ArgumentCaptor<Object> c = ArgumentCaptor.forClass(Object.class);
        verify(mongo, atLeast(0)).insert(c.capture());
        return c.getAllValues().stream().filter(type::isInstance).map(type::cast).toList();
    }

    static SupportTicket ticket(Status s) {
        return SupportTicket.builder().id("t1").number(1005).fingerprint("fp").status(s).feature("E-Sign — Creator › Send document").build();
    }

    @Test void firstTimeOpensATicketAndAlerts() {
        ticketLookups(null, null);
        recorder.record(userEvent("ERR-AAAAAA"));

        List<SupportTicket> tickets = inserted(SupportTicket.class);
        assertThat(tickets).hasSize(1);
        SupportTicket t = tickets.get(0);
        assertThat(t.getStatus()).isEqualTo(Status.OPEN);
        assertThat(t.getNumber()).isEqualTo(1005);
        assertThat(t.getOccurrenceCount()).isEqualTo(1);
        assertThat(t.getFeature()).isEqualTo("E-Sign — Creator › Send document");
        assertThat(t.getEndpoint()).isEqualTo("/api/esign/documents/{id}/send");
        assertThat(t.getErrorType()).isEqualTo("java.lang.IllegalStateException");
        assertThat(t.getActivity()).hasSize(1);
        assertThat(t.getPurgeAt()).isNull();

        List<SupportTicketOccurrence> occ = inserted(SupportTicketOccurrence.class);
        assertThat(occ).hasSize(1);
        assertThat(occ.get(0).getReference()).isEqualTo("ERR-AAAAAA");
        assertThat(occ.get(0).getUserEmail()).isEqualTo("jane@acme.com");
        assertThat(occ.get(0).getExpiresAt()).isEqualTo(LocalDateTime.of(2026, 11, 28, 10, 0).plusDays(90));
        verify(alerts).ticketRaised(any(), eq(false));
    }

    @Test void repeatOfAnOpenTicketOnlyCounts() {
        ticketLookups(null, ticket(Status.IN_PROGRESS));
        recorder.record(userEvent("ERR-BBBBBB"));
        verify(mongo, never()).insert(any(SupportTicket.class));
        verify(mongo).insert(any(SupportTicketOccurrence.class));
        verifyNoInteractions(alerts);
    }

    @Test void resolvedErrorComingBackReopensAndAlerts() {
        ticketLookups(ticket(Status.OPEN), null);
        recorder.record(userEvent("ERR-CCCCCC"));
        verify(alerts).ticketRaised(any(), eq(true));
        verify(mongo, never()).insert(any(SupportTicket.class));
    }

    @Test void ignoredTicketKeepsCountingSilentlyAndPushesItsPurgeDate() {
        ticketLookups(null, ticket(Status.IGNORED));
        recorder.record(userEvent("ERR-DDDDDD"));
        verifyNoInteractions(alerts);
        verify(mongo).updateFirst(argThat((Query q) -> q.toString().contains("IGNORED")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("purgeAt")), eq(SupportTicket.class));
    }

    @Test void concurrentFirstInsertLosesAndCountsOnTheWinnersTicket() {
        when(mongo.findAndModify(argThat((Query q) -> q != null && q.toString().contains("RESOLVED") && !q.toString().contains("$ne")),
                any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class))).thenReturn(null);
        when(mongo.findAndModify(argThat((Query q) -> q != null && q.toString().contains("$ne")),
                any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class)))
                .thenReturn(null, ticket(Status.OPEN));
        when(mongo.insert(any(SupportTicket.class))).thenThrow(new DuplicateKeyException("dup fingerprint"));

        recorder.record(userEvent("ERR-EEEEEE"));
        verifyNoInteractions(alerts);
        verify(mongo).insert(any(SupportTicketOccurrence.class));
    }

    @Test void sameErrorSameFingerprintDifferentEndpointDifferent() {
        ticketLookups(null, null);
        recorder.record(userEvent("ERR-FFFFFF"));
        ErrorEvent e = userEvent("ERR-GGGGGG");
        ErrorEvent other = new ErrorEvent("ERR-HHHHHH", e.occurredAt(), e.kind(), e.error(), "POST", "/api/other", 500,
                e.area(), e.action(), null, e.actorType(), e.userId(), e.userEmail(), e.userName(), e.role(), e.orgId(),
                null, null, null, null);
        recorder.record(e);
        recorder.record(other);
        List<SupportTicket> all = inserted(SupportTicket.class);
        assertThat(all).hasSize(3);
        assertThat(all.get(0).getFingerprint()).isEqualTo(all.get(1).getFingerprint());
        assertThat(all.get(2).getFingerprint()).isNotEqualTo(all.get(0).getFingerprint());
    }

    @Test void errorStormStoresAtMost60RowsPerHourButKeepsTheReference() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 28, 10, 15);
        for (int i = 0; i < SupportTicketRecorder.STORED_OCCURRENCES_PER_HOUR; i++) assertThat(recorder.sample("fp", now)).isTrue();
        assertThat(recorder.sample("fp", now)).isFalse();
        assertThat(recorder.sample("other", now)).isTrue();
        assertThat(recorder.sample("fp", now.plusHours(1))).isTrue();   // next hour starts fresh

        ticketLookups(null, ticket(Status.OPEN));
        for (int i = 0; i < SupportTicketRecorder.STORED_OCCURRENCES_PER_HOUR; i++) recorder.sample("fp", LocalDateTime.of(2026, 11, 28, 10, 0));
        recorder.record(userEvent("ERR-JJJJJJ"));
        verify(mongo, never()).insert(any(SupportTicketOccurrence.class));
        verify(mongo).updateFirst(any(Query.class),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("unstoredReferences")
                        && u.getUpdateObject().toString().contains("ERR-JJJJJJ")), eq(SupportTicket.class));
    }

    @Test void actorLabels() {
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("organizations"))).thenReturn(new Document("name", "Acme"));
        assertThat(recorder.resolveActor(userEvent("ERR-KKKKKK")).label()).isEqualTo("Jane Doe <jane@acme.com> · Admin · Acme");

        when(mongo.findOne(any(Query.class), eq(Document.class), eq("org_api_keys"))).thenReturn(new Document("name", "Zapier"));
        ErrorEvent api = new ErrorEvent("ERR-LLLLLL", LocalDateTime.now(), SupportTicket.Kind.REQUEST, new RuntimeException(),
                "POST", "/api/external/pdf/generate", 500, "External API", "Generate", null, ActorType.API_KEY,
                null, null, null, null, "org1", "k1", "brfy_ab12", null, null);
        SupportTicketRecorder.Actor a = recorder.resolveActor(api);
        assertThat(a.label()).isEqualTo("API key \"Zapier\" (brfy_ab12…) · Acme");
        assertThat(a.key()).isEqualTo("apikey:k1");

        when(tokens.peekSigningToken("tok")).thenReturn(Optional.of(new ESignTokenService.TokenPeek("d1", "Signer@X.com")));
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("esign_documents")))
                .thenReturn(new Document("title", "NDA").append("orgId", "org1"));
        ErrorEvent signer = new ErrorEvent("ERR-MMMMMM", LocalDateTime.now(), SupportTicket.Kind.REQUEST, new RuntimeException(),
                "POST", "/api/esign/sign/{token}/submit", 500, "E-Sign — Client Signing", "Submit", null, ActorType.SIGNER,
                null, null, null, null, null, null, null, "tok", null);
        a = recorder.resolveActor(signer);
        assertThat(a.label()).isEqualTo("Signer Signer@X.com · Document \"NDA\" · Acme");
        assertThat(a.key()).isEqualTo("signer:signer@x.com");
        assertThat(a.orgId()).isEqualTo("org1");
        assertThat(a.documentTitle()).isEqualTo("NDA");

        ErrorEvent job = new ErrorEvent("ERR-NNNNNN", LocalDateTime.now(), SupportTicket.Kind.JOB, new RuntimeException(),
                null, null, null, "Background job", "E-sign reminders", "E-sign reminders", ActorType.SYSTEM,
                null, null, null, null, null, null, null, null, null);
        assertThat(recorder.resolveActor(job).label()).isEqualTo("System · E-sign reminders");
        assertThat(recorder.resolveActor(job).key()).isEqualTo("system");
    }

    @Test void jobsGroupByJobName() {
        ticketLookups(null, null);
        RuntimeException err = new RuntimeException("x");
        recorder.record(new ErrorEvent("ERR-PPPPPP", LocalDateTime.now(), SupportTicket.Kind.JOB, err,
                null, null, null, "Background job", "A", "A", ActorType.SYSTEM, null, null, null, null, null, null, null, null, null));
        recorder.record(new ErrorEvent("ERR-QQQQQQ", LocalDateTime.now(), SupportTicket.Kind.JOB, err,
                null, null, null, "Background job", "B", "B", ActorType.SYSTEM, null, null, null, null, null, null, null, null, null));
        List<SupportTicket> t = inserted(SupportTicket.class);
        assertThat(t).hasSize(2);
        assertThat(t.get(0).getFingerprint()).isNotEqualTo(t.get(1).getFingerprint());
        assertThat(t.get(0).getFeature()).isEqualTo("Background job › A");
    }

    @Test void databaseOutagesFromAnyPlaceShareOneTicket() {
        ticketLookups(null, null);
        Throwable down = new org.springframework.dao.DataAccessResourceFailureException("Timed out",
                new com.mongodb.MongoTimeoutException("Timed out after 30000 ms while waiting for a server"));
        Throwable socket = new com.mongodb.MongoSocketOpenException("Exception opening socket", new com.mongodb.ServerAddress("db.example", 27017));
        recorder.record(new ErrorEvent("ERR-RRRRRR", LocalDateTime.now(), SupportTicket.Kind.JOB, down,
                null, null, null, "Background job", "Bulk email scheduling", "Bulk email scheduling", ActorType.SYSTEM,
                null, null, null, null, null, null, null, null, null));
        ErrorEvent req = userEvent("ERR-SSSSSS");
        recorder.record(new ErrorEvent(req.reference(), req.occurredAt(), req.kind(), socket, req.httpMethod(), req.endpoint(), 500,
                req.area(), req.action(), null, req.actorType(), req.userId(), req.userEmail(), req.userName(), req.role(), req.orgId(),
                null, null, null, null));
        List<SupportTicket> t = inserted(SupportTicket.class);
        assertThat(t).hasSize(2);
        assertThat(t.get(0).getFingerprint()).isEqualTo(t.get(1).getFingerprint());
        assertThat(t.get(0).getFeature()).isEqualTo("Infrastructure › Database unreachable");
        assertThat(t.get(0).getJobName()).isNull();
        // Each occurrence still says where it happened.
        List<SupportTicketOccurrence> o = inserted(SupportTicketOccurrence.class);
        assertThat(o.get(0).getJobName()).isEqualTo("Bulk email scheduling");
        assertThat(o.get(1).getEndpoint()).isEqualTo("/api/esign/documents/{id}/send");
    }
}
