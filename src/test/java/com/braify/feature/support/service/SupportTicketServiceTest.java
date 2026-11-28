package com.braify.feature.support.service;

import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicket.Status;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SupportTicketServiceTest {

    MongoTemplate mongo;
    SupportTicketAlerts alerts;
    SupportTicketService service;
    AppUser me = AppUser.builder().id("pa1").email("pa1@x.com").firstName("Pat").lastName("Admin").role(AppUser.Role.PLATFORM_ADMIN).build();

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        alerts = mock(SupportTicketAlerts.class);
        service = new SupportTicketService(mongo, alerts);
        SupportTicket t = SupportTicket.builder().id("t1").status(Status.OPEN).build();
        when(mongo.findOne(any(Query.class), eq(SupportTicket.class))).thenReturn(t);
        when(mongo.findById("t1", SupportTicket.class)).thenReturn(t);
    }

    @Test void resolvingSetsPurgeDateConditionallyOnTheStatusWeSaw() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class)))
                .thenReturn(SupportTicket.builder().id("t1").status(Status.RESOLVED).build());
        service.updateStatus("t1", Status.RESOLVED, me);
        verify(mongo).findAndModify(argThat((Query q) -> q.toString().contains("OPEN")),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("purgeAt")
                        && u.getUpdateObject().toString().contains("resolvedAt")
                        && u.getUpdateObject().toString().contains("STATUS")),
                any(FindAndModifyOptions.class), eq(SupportTicket.class));
    }

    @Test void reopeningClearsThePurgeDate() {
        when(mongo.findOne(any(Query.class), eq(SupportTicket.class))).thenReturn(SupportTicket.builder().id("t1").status(Status.IGNORED).build());
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class)))
                .thenReturn(SupportTicket.builder().id("t1").status(Status.IN_PROGRESS).build());
        service.updateStatus("t1", Status.IN_PROGRESS, me);
        verify(mongo).findAndModify(any(Query.class),
                argThat((UpdateDefinition u) -> u.getUpdateObject().get("$unset").toString().contains("purgeAt")),
                any(FindAndModifyOptions.class), eq(SupportTicket.class));
    }

    @Test void concurrentChangeIsAConflictNotASilentOverwrite() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class)))
                .thenReturn(null);
        assertThatThrownBy(() -> service.updateStatus("t1", Status.RESOLVED, me)).isInstanceOf(IllegalStateException.class);
    }

    @Test void sameStatusIsANoOp() {
        service.updateStatus("t1", Status.OPEN, me);
        verify(mongo, never()).findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class), eq(SupportTicket.class));
    }

    @Test void notesAreValidated() {
        assertThatThrownBy(() -> service.addNote("t1", "   ", me)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.addNote("t1", "x".repeat(5_001), me)).isInstanceOf(IllegalArgumentException.class);
        service.addNote("t1", "  Looking into it  ", me);
        verify(mongo).updateFirst(any(Query.class),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("text=Looking into it)")
                        && u.getUpdateObject().toString().contains("byName=Pat Admin")),
                eq(SupportTicket.class));
    }

    @Test void onlyActivePlatformAdminsCanBeAssigned() {
        when(alerts.platformAdmins()).thenReturn(List.of(me));
        assertThatThrownBy(() -> service.assign("t1", "someone-else", me)).isInstanceOf(IllegalArgumentException.class);
        service.assign("t1", "pa1", me);
        verify(mongo).updateFirst(any(Query.class),
                argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains("assigneeName=Pat Admin")), eq(SupportTicket.class));
        service.assign("t1", null, me);
        verify(mongo).updateFirst(any(Query.class),
                argThat((UpdateDefinition u) -> u.getUpdateObject().get("$unset") != null), eq(SupportTicket.class));
    }

    @Test void missingTicketIs404Style() {
        when(mongo.findOne(any(Query.class), eq(SupportTicket.class))).thenReturn(null);
        assertThatThrownBy(() -> service.addNote("nope", "hi", me)).hasMessageContaining("not found");
    }

    @Test void referenceSearchMustBeWellFormed() {
        assertThatThrownBy(() -> service.ticketIdForReference("ERR-0000")).isInstanceOf(IllegalArgumentException.class);
        when(mongo.findOne(any(Query.class), eq(SupportTicket.class))).thenReturn(null);
        assertThat(service.ticketIdForReference("err-abcdef")).isNull();   // well-formed, unknown → null (404 upstream)
    }
}
