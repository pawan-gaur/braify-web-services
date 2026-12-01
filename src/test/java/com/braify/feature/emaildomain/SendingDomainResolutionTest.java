package com.braify.feature.emaildomain;

import com.braify.config.infra.email.*;
import com.braify.feature.emailconfig.model.OrgEmailConfig;
import com.braify.feature.emailconfig.model.OrgEmailConfig.EmailProvider;
import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.braify.feature.emaildomain.repository.OrgSendingDomainRepository;
import com.braify.feature.emaildomain.service.SendingDomainHealth;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.platform.model.PlatformProviderDefaults;
import com.braify.feature.platform.repository.PlatformProviderDefaultsRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Which sender an organisation's email goes out with, and the fallback when its domain is rejected. */
class SendingDomainResolutionTest {

    OrganizationRepository orgs;
    PlatformProviderDefaultsRepository platform;
    OrgSendingDomainRepository domains;
    EmailConfigResolver resolver;
    Organization org;

    @BeforeEach
    void setUp() {
        orgs = mock(OrganizationRepository.class);
        platform = mock(PlatformProviderDefaultsRepository.class);
        domains = mock(OrgSendingDomainRepository.class);
        var enc = mock(com.braify.config.EncryptionService.class);
        when(enc.decryptSafe(anyString())).thenAnswer(i -> i.getArgument(0));
        resolver = new EmailConfigResolver(orgs, platform, enc, domains);
        ReflectionTestUtils.setField(resolver, "envResendApiKey", "re_env");
        ReflectionTestUtils.setField(resolver, "envResendFromEmail", "Braify <noreply@braify.com>");
        org = new Organization();
        org.setId("org1");
        when(orgs.findById("org1")).thenReturn(Optional.of(org));
        when(platform.findById(PlatformProviderDefaults.SINGLETON_ID)).thenReturn(Optional.empty());
    }

    OrgSendingDomain domain(OrgSendingDomain.Status s, boolean enabled) {
        OrgSendingDomain d = OrgSendingDomain.builder().orgId("org1").domain("mail.eden.example").status(s).enabled(enabled)
                .fromEmail("billing@mail.eden.example").fromName("Eden Care").replyTo("accounts@eden.example").build();
        when(domains.findByOrgId("org1")).thenReturn(Optional.of(d));
        return d;
    }

    @Test void verifiedDomainSendsThroughThePlatformResendKey() {
        domain(OrgSendingDomain.Status.VERIFIED, true);
        ResolvedEmailConfig c = resolver.resolve("org1");
        assertThat(c.source()).isEqualTo(ResolvedEmailConfig.Source.ORG_DOMAIN);
        assertThat(c.provider()).isEqualTo(EmailProvider.RESEND);
        assertThat(c.fromEmail()).isEqualTo("billing@mail.eden.example");
        assertThat(c.apiKey()).isEqualTo("re_env");
        assertThat(c.replyTo()).isEqualTo("accounts@eden.example");
    }

    @Test void unverifiedOrDisabledDomainFallsBackToBraify() {
        domain(OrgSendingDomain.Status.PENDING, true);
        assertThat(resolver.resolve("org1").source()).isEqualTo(ResolvedEmailConfig.Source.ENV);
        assertThat(resolver.resolve("org1").fromEmail()).isEqualTo("noreply@braify.com");
        domain(OrgSendingDomain.Status.VERIFIED, false);
        assertThat(resolver.resolve("org1").source()).isEqualTo(ResolvedEmailConfig.Source.ENV);
        domain(OrgSendingDomain.Status.TEMPORARY_FAILURE, true);
        assertThat(resolver.resolve("org1").source()).isEqualTo(ResolvedEmailConfig.Source.ENV);
    }

    @Test void ownProviderStillWins() {
        domain(OrgSendingDomain.Status.VERIFIED, true);
        org.setEmailConfig(OrgEmailConfig.builder().provider(EmailProvider.SENDGRID).fromEmail("hi@eden.example").apiKey("sg_x").build());
        assertThat(resolver.resolve("org1").source()).isEqualTo(ResolvedEmailConfig.Source.ORG);
        assertThat(resolver.resolve("org1").provider()).isEqualTo(EmailProvider.SENDGRID);
    }

    @Test void platformOnAnotherProviderMeansNoDomainSending() {
        domain(OrgSendingDomain.Status.VERIFIED, true);
        PlatformProviderDefaults d = new PlatformProviderDefaults();
        d.setEmail(OrgEmailConfig.builder().provider(EmailProvider.SMTP).fromEmail("noreply@braify.com").smtpHost("smtp.x").smtpPort(587).build());
        when(platform.findById(PlatformProviderDefaults.SINGLETON_ID)).thenReturn(Optional.of(d));
        assertThat(resolver.platformResendKey()).isNull();
        assertThat(resolver.resolve("org1").source()).isEqualTo(ResolvedEmailConfig.Source.PLATFORM);
    }

    @Test void systemMailNeverUsesAnOrgDomain() {
        assertThat(resolver.resolve(null).source()).isEqualTo(ResolvedEmailConfig.Source.ENV);
        verifyNoInteractions(domains);
    }

    // ── Send-time fallback ──

    @Test void rejectedDomainIsFlaggedAndTheEmailGoesFromBraify() {
        domain(OrgSendingDomain.Status.VERIFIED, true);
        EmailSender resend = mock(EmailSender.class);
        EmailSenderFactory factory = mock(EmailSenderFactory.class);
        when(factory.get(EmailProvider.RESEND)).thenReturn(resend);
        when(resend.send(argThat(c -> c != null && c.source() == ResolvedEmailConfig.Source.ORG_DOMAIN), any()))
                .thenThrow(new IllegalStateException("Could not send email: The mail.eden.example domain is not verified."));
        when(resend.send(argThat(c -> c != null && c.source() == ResolvedEmailConfig.Source.ENV), any()))
                .thenReturn(new EmailSendResult("id1", "RESEND"));
        SendingDomainHealth health = mock(SendingDomainHealth.class);
        EmailDispatcher dispatcher = new EmailDispatcher(resolver, factory, health);

        EmailSendResult r = dispatcher.sendHtmlEmail("org1", "client@x.example", "Hi", "<p>x</p>", null, "Eden Care");
        assertThat(r.getId()).isEqualTo("id1");
        verify(health).markRejected(eq("org1"), contains("not verified"));
        verify(resend).send(argThat(c -> c.source() == ResolvedEmailConfig.Source.ENV),
                argThat((OutboundEmail m) -> m.fromAddress().equals("noreply@braify.com") && "Eden Care".equals(m.fromName())
                        && "accounts@eden.example".equals(m.replyTo())));
    }

    @Test void otherFailuresAreNotRetried() {
        domain(OrgSendingDomain.Status.VERIFIED, true);
        EmailSender resend = mock(EmailSender.class);
        EmailSenderFactory factory = mock(EmailSenderFactory.class);
        when(factory.get(EmailProvider.RESEND)).thenReturn(resend);
        when(resend.send(any(), any())).thenThrow(new IllegalStateException("Invalid `to` field"));
        SendingDomainHealth health = mock(SendingDomainHealth.class);
        EmailDispatcher dispatcher = new EmailDispatcher(resolver, factory, health);
        assertThatThrownBy(() -> dispatcher.sendHtmlEmail("org1", "bad", "Hi", "<p>x</p>", null)).hasMessageContaining("Invalid");
        verify(resend, times(1)).send(any(), any());
        verifyNoInteractions(health);
    }

    @Test void domainProblemDetection() {
        assertThat(SendingDomainHealth.isDomainProblem(new RuntimeException("The x.com domain is not verified. Please verify"))).isTrue();
        assertThat(SendingDomainHealth.isDomainProblem(new RuntimeException("wrap", new RuntimeException("Domain not found")))).isTrue();
        assertThat(SendingDomainHealth.isDomainProblem(new RuntimeException("Rate limit exceeded"))).isFalse();
    }
}
