package com.braify.feature.emaildomain.service;

import com.braify.config.infra.email.EmailConfigResolver;
import com.braify.config.infra.email.EmailSenderFactory;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.braify.feature.emaildomain.repository.OrgSendingDomainRepository;
import com.braify.feature.emaillog.service.EmailLogService;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class OrgSendingDomainServiceTest {

    OrgSendingDomainRepository repo;
    ResendDomainApi resend;
    OrgSendingDomainService svc;
    AppUser pa = AppUser.builder().id("pa").email("pa@braify.com").role(AppUser.Role.PLATFORM_ADMIN).build();
    AppUser orgAdmin = AppUser.builder().id("oa").email("oa@eden.example").role(AppUser.Role.ORG_ADMIN).organizationId("org1").build();

    @BeforeEach
    void setUp() {
        repo = mock(OrgSendingDomainRepository.class);
        resend = mock(ResendDomainApi.class);
        OrganizationRepository orgs = mock(OrganizationRepository.class);
        Organization org = new Organization();
        org.setId("org1");
        when(orgs.findById("org1")).thenReturn(Optional.of(org));
        Organization other = new Organization();
        other.setId("org2");
        when(orgs.findById("org2")).thenReturn(Optional.of(other));
        EmailConfigResolver resolver = mock(EmailConfigResolver.class);
        when(resolver.platformResendKey()).thenReturn("re_platform");
        svc = new OrgSendingDomainService(repo, orgs, resend, resolver, mock(EmailSenderFactory.class), mock(EmailLogService.class), mock(AuditLogService.class),
                mock(com.braify.feature.billing.service.PlanAccessService.class));
        ReflectionTestUtils.setField(svc, "platformFrom", "Braify <noreply@send.braify.com>");
        ReflectionTestUtils.setField(svc, "adminApiKey", "");
        when(repo.findByOrgId(anyString())).thenReturn(Optional.empty());
        when(repo.findByDomain(anyString())).thenReturn(Optional.empty());
        when(repo.save(any(OrgSendingDomain.class))).thenAnswer(i -> i.getArgument(0));
        when(resend.create(anyString(), anyString(), anyString())).thenReturn(new ResendDomainApi.DomainInfo("rd_1", "not_started",
                List.of(OrgSendingDomain.DnsRecord.builder().record("DKIM").type("TXT").name("resend._domainkey.mail.eden.example").value("p=MIG…").build())));
    }

    @Test void addCreatesTheDomainInResendAndStoresTheRecords() {
        OrgSendingDomain d = svc.add("org1", new OrgSendingDomainService.AddRequest(" https://Mail.Eden.Example/ ", "Billing@Mail.Eden.Example",
                "Eden Care", "Accounts@Eden.Example", null), orgAdmin);
        assertThat(d.getDomain()).isEqualTo("mail.eden.example");
        assertThat(d.getFromEmail()).isEqualTo("billing@mail.eden.example");
        assertThat(d.getReplyTo()).isEqualTo("accounts@eden.example");
        assertThat(d.getStatus()).isEqualTo(OrgSendingDomain.Status.NOT_STARTED);
        assertThat(d.getRecords()).hasSize(1);
        assertThat(d.getRegion()).isEqualTo("us-east-1");
        verify(resend).create("re_platform", "mail.eden.example", "us-east-1");
    }

    @Test void domainValidation() {
        assertThatThrownBy(() -> svc.normaliseDomain("gmail.com")).hasMessageContaining("gmail.com");
        assertThatThrownBy(() -> svc.normaliseDomain("mail.braify.com")).hasMessageContaining("platform");
        assertThatThrownBy(() -> svc.normaliseDomain("not a domain")).hasMessageContaining("mail.yourcompany.com");
        assertThat(svc.normaliseDomain("ops@Eden.Example")).isEqualTo("eden.example");
        assertThatThrownBy(() -> OrgSendingDomainService.sender("noreply@other.example", "mail.eden.example")).hasMessageContaining("must be on");
        assertThatThrownBy(() -> OrgSendingDomainService.sender("noreply@eden.example", "mail.eden.example")).hasMessageContaining("must be on");
    }

    @Test void oneDomainPerOrgAndPerDomain() {
        when(repo.findByDomain("mail.eden.example")).thenReturn(Optional.of(OrgSendingDomain.builder().orgId("org2").build()));
        assertThatThrownBy(() -> svc.add("org1", new OrgSendingDomainService.AddRequest("mail.eden.example", "a@mail.eden.example", null, null, null), pa))
                .hasMessageContaining("another organisation");
        when(repo.findByOrgId("org1")).thenReturn(Optional.of(OrgSendingDomain.builder().orgId("org1").build()));
        assertThatThrownBy(() -> svc.add("org1", new OrgSendingDomainService.AddRequest("x.example", "a@x.example", null, null, null), pa))
                .hasMessageContaining("already has");
        verify(resend, never()).create(anyString(), anyString(), anyString());
    }

    @Test void orgAdminsOnlyForTheirOwnOrg() {
        assertThatThrownBy(() -> svc.view("org2", orgAdmin)).isInstanceOf(AccessDeniedException.class);
        AppUser plainAdmin = AppUser.builder().id("a").role(AppUser.Role.ADMIN).organizationId("org1").build();
        assertThatThrownBy(() -> svc.view("org1", plainAdmin)).isInstanceOf(AccessDeniedException.class);
        assertThat(svc.view("org2", pa)).containsKey("domain");
    }

    @Test void refreshRecordsVerification() {
        OrgSendingDomain d = OrgSendingDomain.builder().orgId("org1").domain("mail.eden.example").resendDomainId("rd_1")
                .status(OrgSendingDomain.Status.PENDING).lastError("old").build();
        when(resend.get("re_platform", "rd_1")).thenReturn(new ResendDomainApi.DomainInfo("rd_1", "verified", List.of()));
        OrgSendingDomain after = svc.refresh(d, null);
        assertThat(after.getStatus()).isEqualTo(OrgSendingDomain.Status.VERIFIED);
        assertThat(after.getVerifiedAt()).isNotNull();
        assertThat(after.getLastError()).isNull();
    }

    @Test void testSendNeedsAVerifiedDomain() {
        when(repo.findByOrgId("org1")).thenReturn(Optional.of(OrgSendingDomain.builder().orgId("org1").status(OrgSendingDomain.Status.PENDING).build()));
        assertThatThrownBy(() -> svc.sendTest("org1", "me@x.example", pa)).hasMessageContaining("isn't verified");
    }

    @Test void adminKeyIsPreferredForManagingDomains() {
        ReflectionTestUtils.setField(svc, "adminApiKey", "re_admin");
        assertThat(svc.apiKey()).isEqualTo("re_admin");
    }
}
