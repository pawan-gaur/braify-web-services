package com.braify.security;

import com.braify.feature.platform.model.PlatformSettings;
import com.braify.feature.platform.service.PlatformSettingsService;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class SetupRequiredInterceptorTest {

    private static SetupRequiredInterceptor interceptor(boolean platformRequires, boolean orgRequires) {
        PlatformSettings settings = new PlatformSettings();
        settings.getSecurity().getMfa().setRequired(platformRequires);
        PlatformSettingsService pss = mock(PlatformSettingsService.class);
        when(pss.getSettings()).thenReturn(settings);
        OrgFeatureAccessService org = mock(OrgFeatureAccessService.class);
        when(org.orgRequiresMfa(any())).thenReturn(orgRequires);
        return new SetupRequiredInterceptor(org, pss);
    }

    private static AppUser user(boolean mustChangePassword, boolean mfaEnabled) {
        AppUser u = new AppUser();
        u.setRole(AppUser.Role.USER); u.setOrganizationId("o1");
        u.setMustChangePassword(mustChangePassword); u.setMfaEnabled(mfaEnabled);
        return u;
    }

    @Test
    void pendingWhenPasswordMustChangeOrRequiredMfaMissing() {
        assertThat(interceptor(false, false).setupPending(user(true, false))).isTrue();
        assertThat(interceptor(true, false).setupPending(user(false, false))).isTrue();   // platform-wide
        assertThat(interceptor(false, true).setupPending(user(false, false))).isTrue();   // org policy
        assertThat(interceptor(true, true).setupPending(user(false, true))).isFalse();    // enrolled
        assertThat(interceptor(false, false).setupPending(user(false, false))).isFalse();
    }

    @Test
    void onlySetupEndpointsAreReachable() {
        assertThat(SetupRequiredInterceptor.allowed("/api/auth/mfa/setup", AppUser.Role.USER)).isTrue();
        assertThat(SetupRequiredInterceptor.allowed("/api/profile/me/password", AppUser.Role.USER)).isTrue();
        assertThat(SetupRequiredInterceptor.allowed("/api/storage/upload", AppUser.Role.USER)).isTrue();
        assertThat(SetupRequiredInterceptor.allowed("/api/templates", AppUser.Role.USER)).isFalse();
        assertThat(SetupRequiredInterceptor.allowed("/api/esign/documents", AppUser.Role.ORG_ADMIN)).isFalse();
        assertThat(SetupRequiredInterceptor.allowed("/api/storage/abc", AppUser.Role.USER)).isFalse();
    }

    @Test
    void platformAdminCanReachThePolicyThatRequiresMfa() {
        assertThat(SetupRequiredInterceptor.allowed("/api/platform/settings", AppUser.Role.PLATFORM_ADMIN)).isTrue();
        assertThat(SetupRequiredInterceptor.allowed("/api/platform/settings", AppUser.Role.ORG_ADMIN)).isFalse();
        assertThat(SetupRequiredInterceptor.allowed("/api/organizations", AppUser.Role.PLATFORM_ADMIN)).isFalse();
    }
}
