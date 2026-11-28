package com.braify.feature.user.service;

import com.braify.feature.user.dto.UserSummaryResponse;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class UserSummaryServiceTest {

    private static AppUser user(String id, AppUser.Role role, String org) {
        AppUser u = new AppUser();
        u.setId(id);
        u.setRole(role);
        u.setOrganizationId(org);
        return u;
    }

    private final AppUser pa       = user("pa", AppUser.Role.PLATFORM_ADMIN, null);
    private final AppUser orgAdmin = user("oa", AppUser.Role.ORG_ADMIN, "A");
    private final AppUser admin    = user("ad", AppUser.Role.ADMIN, "A");
    private final AppUser member   = user("us", AppUser.Role.USER, "A");
    private final AppUser other    = user("ot", AppUser.Role.USER, "B");

    @Test
    void viewingIsLimitedToTheSameOrg() {
        assertThat(UserSummaryService.canView(admin, member)).isTrue();
        assertThat(UserSummaryService.canView(member, admin)).isTrue();
        assertThat(UserSummaryService.canView(orgAdmin, other)).isFalse();
        assertThat(UserSummaryService.canView(pa, other)).isTrue();
    }

    @Test
    void documentsFollowTheESignListScope() {
        assertThat(UserSummaryService.canSeeDocuments(orgAdmin, member)).isTrue();
        assertThat(UserSummaryService.canSeeDocuments(admin, member)).isFalse();   // admins see only their own docs
        assertThat(UserSummaryService.canSeeDocuments(member, member)).isTrue();
        assertThat(UserSummaryService.canSeeDocuments(orgAdmin, other)).isFalse();
        assertThat(UserSummaryService.canSeeDocuments(pa, other)).isTrue();
    }

    @Test
    void activityFollowsTheAuditLogScope() {
        assertThat(UserSummaryService.canSeeActivity(orgAdmin, admin)).isTrue();
        assertThat(UserSummaryService.canSeeActivity(admin, member)).isTrue();
        assertThat(UserSummaryService.canSeeActivity(admin, orgAdmin)).isFalse();  // hidden from admins
        assertThat(UserSummaryService.canSeeActivity(member, admin)).isFalse();
        assertThat(UserSummaryService.canSeeActivity(orgAdmin, other)).isFalse();
    }

    @Test
    void statusesAreGrouped() {
        Map<String, Long> by = new LinkedHashMap<>();
        by.put("DRAFT", 1L); by.put("PENDING", 2L); by.put("PARTIALLY_SIGNED", 1L);
        by.put("COMPLETED", 4L); by.put("CANCELLED", 1L); by.put("BOGUS", 3L);
        UserSummaryResponse.ESignStats s = UserSummaryService.toStats(by);
        assertThat(s.getTotal()).isEqualTo(12);
        assertThat(s.getDrafts()).isEqualTo(1);
        assertThat(s.getAwaiting()).isEqualTo(3);
        assertThat(s.getCompleted()).isEqualTo(4);
        assertThat(s.getClosed()).isEqualTo(1);
    }
}
