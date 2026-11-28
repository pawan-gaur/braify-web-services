package com.braify.feature.user.service;

import com.braify.feature.user.model.AppUser;
import com.braify.feature.user.model.AppUser.Role;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class UserRolePermissionTest {

    private static AppUser u(String id, Role role) {
        AppUser a = new AppUser(); a.setId(id); a.setRole(role); a.setOrganizationId("A"); return a;
    }

    @Test
    void adminCannotMintOrgAdminsOrAdmins() {      // the escalation bug
        assertThat(UserService.canAssignRole(Role.ADMIN, Role.ORG_ADMIN)).isFalse();
        assertThat(UserService.canAssignRole(Role.ADMIN, Role.ADMIN)).isFalse();
        assertThat(UserService.canAssignRole(Role.ADMIN, Role.USER)).isTrue();
        assertThat(UserService.canAssignRole(Role.USER, Role.USER)).isFalse();
    }

    @Test
    void orgAdminCanAppointCoOwnersButNotPlatformAdmins() {
        assertThat(UserService.canAssignRole(Role.ORG_ADMIN, Role.ORG_ADMIN)).isTrue();
        assertThat(UserService.canAssignRole(Role.ORG_ADMIN, Role.PLATFORM_ADMIN)).isFalse();
        assertThat(UserService.canAssignRole(Role.ORG_ADMIN, Role.SIGNER)).isFalse();
        assertThat(UserService.canAssignRole(Role.PLATFORM_ADMIN, Role.PLATFORM_ADMIN)).isTrue();
    }

    @Test
    void whoCanManageWhom() {
        AppUser oa = u("oa", Role.ORG_ADMIN), oa2 = u("oa2", Role.ORG_ADMIN),
                ad = u("ad", Role.ADMIN), ad2 = u("ad2", Role.ADMIN), us = u("us", Role.USER),
                pa = u("pa", Role.PLATFORM_ADMIN);
        assertThat(UserService.canManage(ad, oa)).isFalse();    // the takeover bug
        assertThat(UserService.canManage(ad, ad2)).isFalse();
        assertThat(UserService.canManage(ad, us)).isTrue();
        assertThat(UserService.canManage(oa, oa2)).isTrue();    // remove a departed owner
        assertThat(UserService.canManage(oa, pa)).isFalse();
        assertThat(UserService.canManage(oa, oa)).isFalse();    // not yourself
        assertThat(UserService.canManage(pa, oa)).isTrue();
    }
}
