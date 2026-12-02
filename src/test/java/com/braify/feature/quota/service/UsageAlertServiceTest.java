package com.braify.feature.quota.service;

import com.braify.feature.notification.service.NotificationService;
import com.braify.feature.quota.model.OrgUsage;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.user.repository.AppUserRepository;
import com.mongodb.client.result.UpdateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.List;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class UsageAlertServiceTest {

    MongoTemplate mongo = mock(MongoTemplate.class);
    AppUserRepository users = mock(AppUserRepository.class);
    NotificationService notifications = mock(NotificationService.class);
    UsageAlertService alerts = new UsageAlertService(mongo, users, notifications);

    @BeforeEach
    void setUp() {
        AppUser admin = AppUser.builder().id("u1").role(AppUser.Role.ORG_ADMIN).build();
        when(users.findByOrganizationIdAndActiveTrueAndRoleIn(eq("o1"), anyList())).thenReturn(List.of(admin));
    }

    private void firstTime(boolean first) {
        when(mongo.upsert(any(Query.class), any(Update.class), eq(OrgUsage.class)))
                .thenReturn(UpdateResult.acknowledged(1, first ? 1L : 0L, null));
    }

    @Test void below80PercentSendsNothing() {
        alerts.check("o1", "esign", "e-sign documents", 23, 30, false);
        verifyNoInteractions(notifications);
        verify(mongo, never()).upsert(any(Query.class), any(Update.class), eq(OrgUsage.class));
    }

    @Test void at80PercentAdminsAreToldOnce() {
        firstTime(true);
        alerts.check("o1", "esign", "e-sign documents", 24, 30, false);
        verify(notifications).notify(eq("o1"), eq("u1"), eq("billing.usage.80"), contains("80%"), eq(UsageAlertService.LINK));
        firstTime(false);
        alerts.check("o1", "esign", "e-sign documents", 25, 30, false);
        verify(notifications, times(1)).notify(any(), any(), any(), any(), any());
    }

    @Test void at100PercentTheMessageDependsOnOverage() {
        firstTime(true);
        alerts.check("o1", "esign", "e-sign documents", 30, 30, false);
        verify(notifications).notify(eq("o1"), eq("u1"), eq("billing.usage.100"), contains("Upgrade"), any());
        alerts.check("o1", "pdfs", "PDFs", 1500, 1500, true);
        verify(notifications).notify(eq("o1"), eq("u1"), eq("billing.usage.100"), contains("billed from your price list"), any());
    }

    @Test void unlimitedOrNoAllowanceNeverAlerts() {
        alerts.check("o1", "api", "API calls", 999, -1, true);
        alerts.check("o1", "api", "API calls", 999, 0, true);
        verifyNoInteractions(notifications);
    }
}
