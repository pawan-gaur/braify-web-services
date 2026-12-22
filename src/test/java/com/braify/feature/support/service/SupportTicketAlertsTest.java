package com.braify.feature.support.service;

import com.braify.config.infra.email.EmailBrandVars;
import com.braify.config.infra.email.EmailDispatcher;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.internaltemplate.InternalEmailTemplateService;
import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.user.model.AppUser;
import org.bson.Document;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings("unchecked")
class SupportTicketAlertsTest {

    MongoTemplate mongo;
    NotificationService notifications;
    EmailDispatcher dispatcher;
    EmailLogService emailLog;
    SupportTicketAlerts alerts;

    static <T> ObjectProvider<T> provider(T t) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getObject()).thenReturn(t);
        when(p.getIfAvailable()).thenReturn(t);
        return p;
    }

    @BeforeEach
    void setUp() {
        mongo = mock(MongoTemplate.class);
        notifications = mock(NotificationService.class);
        dispatcher = mock(EmailDispatcher.class);
        emailLog = mock(EmailLogService.class);
        when(emailLog.recorded(any(), any())).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        InternalEmailTemplateService templates = mock(InternalEmailTemplateService.class);
        when(templates.find(any())).thenReturn(Optional.empty());
        alerts = new SupportTicketAlerts(mongo, notifications, provider(dispatcher), provider(emailLog),
                provider(templates), provider(mock(EmailBrandVars.class)), "https://app.example.com/");

        AppUser a = new AppUser(); a.setId("pa1"); a.setEmail("pa1@x.com"); a.setFirstName("Pat");
        AppUser b = new AppUser(); b.setId("pa2"); b.setEmail("pa2@x.com");
        when(mongo.find(any(Query.class), eq(AppUser.class))).thenReturn(List.of(a, b));
    }

    static SupportTicket ticket() {
        return SupportTicket.builder().id("t1").number(1042).feature("Sign-in & accounts › Login")
                .errorType("java.lang.NullPointerException").message("<script>alert(1)</script>")
                .lastActorLabel("Jane <jane@acme.com>").lastReference("ERR-ABCDEF").lastSeenAt(LocalDateTime.now()).build();
    }

    @Test void everyPlatformAdminGetsABellAndAnEmail() {
        alerts.ticketRaised(ticket(), false);
        verify(notifications).notify(isNull(), eq("pa1"), eq("SUPPORT_TICKET"), contains("New error: #1042"), eq("/support-tickets/t1"));
        verify(notifications).notify(isNull(), eq("pa2"), eq("SUPPORT_TICKET"), anyString(), eq("/support-tickets/t1"));
        verify(dispatcher).sendHtmlEmail(isNull(), eq("pa1@x.com"), eq("[Braify] New error #1042: Sign-in & accounts › Login"), anyString(),
                // Plain text here: EmailDispatcher HTML-escapes every placeholder value when it
                // fills the body (see EmailPlaceholderEscapingTest).
                argThat(vars -> "<script>alert(1)</script>".equals(vars.get("errorMessage"))
                        && "Sign-in & accounts › Login".equals(vars.get("feature"))
                        && "https://app.example.com/support-tickets/t1".equals(vars.get("ticketLink"))));
        verify(dispatcher).sendHtmlEmail(isNull(), eq("pa2@x.com"), anyString(), anyString(), anyMap());
    }

    @Test void reopenedWording() {
        alerts.ticketRaised(ticket(), true);
        verify(notifications).notify(isNull(), eq("pa1"), anyString(), startsWith("Error is back: #1042"), anyString());
        verify(dispatcher).sendHtmlEmail(isNull(), eq("pa1@x.com"), startsWith("[Braify] Error is back #1042"), anyString(), anyMap());
    }

    @Test void overTheHourlyEmailLimitOnlyTheBellRings() {
        when(mongo.findAndModify(any(Query.class), any(UpdateDefinition.class), any(FindAndModifyOptions.class),
                eq(Document.class), eq("support_alert_budget"))).thenThrow(new DuplicateKeyException("full"));
        alerts.ticketRaised(ticket(), false);
        verify(notifications, times(2)).notify(any(), anyString(), anyString(), anyString(), anyString());
        verifyNoInteractions(dispatcher);
    }

    @Test void budgetQueryOnlyMatchesWhileUnderTheLimit() {
        assertThat(alerts.claimEmailBudget(LocalDateTime.of(2026, 11, 28, 10, 59))).isTrue();
        verify(mongo).findAndModify(argThat((Query q) -> q.toString().contains("2026-11-28T10:00")
                        && q.toString().contains("$lt") && q.toString().contains(String.valueOf(SupportTicketAlerts.EMAIL_EVENTS_PER_HOUR))),
                any(UpdateDefinition.class), argThat(FindAndModifyOptions::isUpsert), eq(Document.class), eq("support_alert_budget"));
    }

    @Test void oneFailingEmailDoesNotStopTheOthers() {
        when(dispatcher.sendHtmlEmail(isNull(), eq("pa1@x.com"), anyString(), anyString(), anyMap())).thenThrow(new RuntimeException("smtp down"));
        alerts.ticketRaised(ticket(), false);
        verify(dispatcher).sendHtmlEmail(isNull(), eq("pa2@x.com"), anyString(), anyString(), anyMap());
    }

    @Test void noPlatformAdminsNoAlerts() {
        when(mongo.find(any(Query.class), eq(AppUser.class))).thenReturn(List.of());
        alerts.ticketRaised(ticket(), false);
        verifyNoInteractions(notifications, dispatcher);
    }
}
