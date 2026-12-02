package com.braify.feature.quota.service;

import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.quota.exception.QuotaExceededException;
import com.braify.feature.quota.model.OrgQuotaConfig;
import com.braify.feature.quota.model.OrgUsage;
import com.braify.feature.quota.repository.OrgQuotaConfigRepository;
import com.braify.feature.quota.repository.OrgUsageRepository;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.shared.SubscriptionPlan;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.AuditorAware;
import org.springframework.data.mongodb.core.FindAndModifyOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class QuotaServiceTest {

    OrgQuotaConfigRepository configs = mock(OrgQuotaConfigRepository.class);
    OrgUsageRepository usage = mock(OrgUsageRepository.class);
    MongoTemplate mongo = mock(MongoTemplate.class);
    @SuppressWarnings("unchecked")
    AuditorAware<String> auditor = mock(AuditorAware.class);
    QuotaService svc;

    @BeforeEach
    void setUp() {
        when(auditor.getCurrentAuditor()).thenReturn(Optional.of("test"));
        when(configs.save(any())).thenAnswer(i -> i.getArgument(0));
        svc = new QuotaService(configs, usage, mock(AppUserRepository.class), mock(OrganizationRepository.class), mongo, auditor,
                mock(com.braify.feature.fileupload.repository.OrgFileUsageRepository.class),
                mock(com.braify.feature.emaillog.service.EmailCounts.class),
                mock(com.braify.feature.invoicing.service.UsageLedger.class), mock(UsageAlertService.class));
    }

    private OrgQuotaConfig saved() {
        ArgumentCaptor<OrgQuotaConfig> c = ArgumentCaptor.forClass(OrgQuotaConfig.class);
        verify(configs, atLeastOnce()).save(c.capture());
        return c.getValue();
    }

    @Test
    void planChangeWithoutOverrideUsesPlanDefaults() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1").maxDocsPerMonth(9999).build()));
        svc.applyPlanDefaults("o1", SubscriptionPlan.PROFESSIONAL);
        assertThat(saved().getMaxDocsPerMonth()).isEqualTo(SubscriptionPlan.PROFESSIONAL.defaultMaxDocsPerMonth);
    }

    @Test
    void planChangeKeepsHigherCustomLimitsAndRaisesLowerOnes() {
        OrgQuotaConfig custom = OrgQuotaConfig.builder().organizationId("o1").overridden(true)
                .maxDocsPerMonth(5000).maxUsers(1).maxStorageMb(-1).maxApiCallsPerMonth(10).build();
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(custom));
        svc.applyPlanDefaults("o1", SubscriptionPlan.PROFESSIONAL);
        OrgQuotaConfig c = saved();
        assertThat(c.getMaxDocsPerMonth()).isEqualTo(5000);                                    // custom > plan: kept
        assertThat(c.getMaxUsers()).isEqualTo(SubscriptionPlan.PROFESSIONAL.defaultMaxUsers);  // custom < plan: raised
        assertThat(c.getMaxStorageMb()).isEqualTo(-1);                                          // unlimited stays unlimited
        assertThat(c.isOverridden()).isTrue();
    }

    @Test
    void adminPlanAssignmentClearsTheOverride() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1").overridden(true).maxDocsPerMonth(5000).build()));
        svc.resetToDefaults("o1", SubscriptionPlan.FREE);
        OrgQuotaConfig c = saved();
        assertThat(c.isOverridden()).isFalse();
        assertThat(c.getMaxDocsPerMonth()).isEqualTo(SubscriptionPlan.FREE.defaultMaxDocsPerMonth);
    }

    @Test
    void docsQuotaRejectsWhenTheAtomicIncrementFindsNoRoom() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1").maxDocsPerMonth(10).build()));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class))).thenReturn(null);
        when(usage.findByOrganizationIdAndYearAndMonth(eq("o1"), anyInt(), anyInt()))
                .thenReturn(Optional.of(OrgUsage.builder().organizationId("o1").docsGenerated(6).esignSent(4).build()));
        assertThatThrownBy(() -> svc.checkAndIncrementDocs("o1")).isInstanceOf(QuotaExceededException.class);
    }

    @Test
    void docsQuotaIncrementsWithALimitCondition() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1").maxDocsPerMonth(10).build()));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class))).thenReturn(new OrgUsage());
        svc.checkAndIncrementEsign("o1");
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        verify(mongo).findAndModify(q.capture(), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class));
        String filter = q.getValue().getQueryObject().toJson();
        assertThat(filter).contains("$expr").contains("$lt").contains("docsGenerated").contains("esignSent");
    }

    @Test
    void apiCallsAndSmsUseTheirOwnLimits() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1").maxApiCallsPerMonth(100).maxSmsPerMonth(0).build()));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class))).thenReturn(null);
        assertThat(svc.tryConsumeApiCall("o1")).contains("limit reached");
        assertThat(svc.tryConsumeSms("o1")).isFalse();
    }

    @Test
    void legacyConfigsGetTheProfessionalSmsAllowance() {
        assertThat(QuotaService.smsLimit(OrgQuotaConfig.builder().build())).isEqualTo(SubscriptionPlan.PROFESSIONAL.defaultMaxSmsPerMonth);
        assertThat(QuotaService.smsLimit(OrgQuotaConfig.builder().maxSmsPerMonth(-1).build())).isEqualTo(-1);
    }

    // ── New plans: separate e-sign allowance, overage, alerts ───────────────────

    @Test
    void newPlansGetSeparateEsignAllowanceAndOverage() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.empty());
        svc.resetToDefaults("o1", SubscriptionPlan.TEAM);
        OrgQuotaConfig c = saved();
        assertThat(c.getMaxDocsPerMonth()).isEqualTo(1_500);
        assertThat(c.getMaxEsignPerMonth()).isEqualTo(150);
        assertThat(c.getMaxEmailsPerMonth()).isEqualTo(15_000);
        assertThat(c.getIncludedUsers()).isEqualTo(5);
        assertThat(c.getMaxUsers()).isEqualTo(-1);
        assertThat(c.isAllowOverage()).isTrue();
    }

    @Test
    void legacySharedPoolConfigMovingToTeamGetsAnEsignAllowance() {
        OrgQuotaConfig legacy = OrgQuotaConfig.builder().organizationId("o1").overridden(true).maxDocsPerMonth(5000).build();
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(legacy));
        svc.applyPlanDefaults("o1", SubscriptionPlan.TEAM);
        OrgQuotaConfig c = saved();
        assertThat(c.getMaxEsignPerMonth()).isEqualTo(150);
        assertThat(c.getMaxDocsPerMonth()).isEqualTo(5000);
        assertThat(c.isAllowOverage()).isTrue();
        assertThat(QuotaService.sharedDocsPool(c)).isFalse();
    }

    @Test
    void legacyProKeepsTheSharedDocumentsPool() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.empty());
        svc.resetToDefaults("o1", SubscriptionPlan.PROFESSIONAL);
        assertThat(QuotaService.sharedDocsPool(saved())).isTrue();
    }

    @Test
    void ceilingIsTheAllowanceWithoutOverageAndACapWithIt() {
        OrgQuotaConfig noOverage = OrgQuotaConfig.builder().build();
        OrgQuotaConfig overage = OrgQuotaConfig.builder().allowOverage(true).build();
        assertThat(QuotaService.ceiling(30, noOverage)).isEqualTo(30);
        assertThat(QuotaService.ceiling(150, overage)).isEqualTo(150L * SubscriptionPlan.OVERAGE_CAP_FACTOR);
        assertThat(QuotaService.ceiling(-1, overage)).isEqualTo(-1);
        assertThat(QuotaService.ceiling(0, overage)).isEqualTo(-1);   // Pay as you go: nothing included, no cap
        assertThat(QuotaService.ceiling(150, OrgQuotaConfig.builder().allowOverage(true).overageCapFactor(0).build())).isEqualTo(-1);
        assertThat(QuotaService.ceiling(150, OrgQuotaConfig.builder().allowOverage(true).overageCapFactor(2).build())).isEqualTo(300);
    }

    @Test
    void esignCountsAgainstItsOwnAllowanceUpToTheOverageCap() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1")
                .maxDocsPerMonth(1500).maxEsignPerMonth(150).allowOverage(true).build()));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class)))
                .thenReturn(OrgUsage.builder().esignSent(151).build());
        svc.checkAndIncrementEsign("o1");
        ArgumentCaptor<Query> q = ArgumentCaptor.forClass(Query.class);
        verify(mongo).findAndModify(q.capture(), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class));
        String filter = q.getValue().getQueryObject().toJson();
        assertThat(filter).contains("esignSent").doesNotContain("docsGenerated").contains("750");
    }

    @Test
    void starterBlocksAtTheAllowance() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1")
                .maxDocsPerMonth(200).maxEsignPerMonth(30).build()));
        when(mongo.findAndModify(any(Query.class), any(Update.class), any(FindAndModifyOptions.class), eq(OrgUsage.class))).thenReturn(null);
        assertThatThrownBy(() -> svc.checkAndIncrementEsign("o1")).isInstanceOf(QuotaExceededException.class)
                .hasMessageContaining("e-sign");
    }

    @Test
    void bulkPdfCapacityUsesThePdfAllowanceOnly() {
        when(configs.findByOrganizationId("o1")).thenReturn(Optional.of(OrgQuotaConfig.builder().organizationId("o1")
                .maxDocsPerMonth(200).maxEsignPerMonth(30).build()));
        when(usage.findByOrganizationIdAndYearAndMonth(eq("o1"), anyInt(), anyInt()))
                .thenReturn(Optional.of(OrgUsage.builder().organizationId("o1").docsGenerated(150).esignSent(30).build()));
        svc.checkPdfBulkCapacity("o1", 50);                                     // 150 + 50 = 200: fits (e-sign not counted)
        assertThatThrownBy(() -> svc.checkPdfBulkCapacity("o1", 51)).isInstanceOf(QuotaExceededException.class);
        assertThatThrownBy(() -> svc.checkEsignBulkCapacity("o1", 1)).isInstanceOf(QuotaExceededException.class);
    }
}
