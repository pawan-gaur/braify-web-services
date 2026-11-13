package com.braify.feature.sharing.service;

import com.braify.feature.sharing.model.SharedTemplate;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;

import java.util.List;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class SharedTemplateAccessTest {

    private static AppUser user(String org) {
        return AppUser.builder().organizationId(org).role(AppUser.Role.ORG_ADMIN).build();
    }

    private static SharedTemplateAccess withShares(SharedTemplate.Permission... perms) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        List<SharedTemplate> shares = java.util.Arrays.stream(perms)
                .map(p -> SharedTemplate.builder().permission(p).templateType(SharedTemplate.TemplateType.TEMPLATE).build()).toList();
        when(mongo.find(any(Query.class), eq(SharedTemplate.class))).thenReturn(shares);
        return new SharedTemplateAccess(mongo);
    }

    @Test
    void ownerAndPlatformAdminAlwaysAllowed() {
        SharedTemplateAccess a = withShares();
        assertThatCode(() -> a.requireUse("t1", SharedTemplate.TemplateType.TEMPLATE, "owner", user("owner"))).doesNotThrowAnyException();
        AppUser pa = AppUser.builder().role(AppUser.Role.PLATFORM_ADMIN).build();
        assertThatCode(() -> a.requireUse("t1", SharedTemplate.TemplateType.TEMPLATE, "owner", pa)).doesNotThrowAnyException();
    }

    @Test
    void viewShareCannotGenerate_useShareCan() {
        assertThatThrownBy(() -> withShares(SharedTemplate.Permission.VIEW)
                .requireUse("t1", SharedTemplate.TemplateType.TEMPLATE, "owner", user("other")))
                .isInstanceOf(AccessDeniedException.class);
        assertThatCode(() -> withShares(SharedTemplate.Permission.USE)
                .requireUse("t1", SharedTemplate.TemplateType.TEMPLATE, "owner", user("other"))).doesNotThrowAnyException();
        assertThat(withShares(SharedTemplate.Permission.VIEW, SharedTemplate.Permission.USE)
                .grant("t1", SharedTemplate.TemplateType.TEMPLATE, "other")).contains(SharedTemplate.Permission.USE);
    }

    @Test
    void noShareNoAccess() {
        assertThat(withShares().grant("t1", SharedTemplate.TemplateType.TEMPLATE, "other")).isEmpty();
    }

    @Test
    void sharedUseIsChargedToTheCallersOrg() {
        assertThat(SharedTemplateAccess.chargeOrg(user("other"), "owner")).isEqualTo("other");
        assertThat(SharedTemplateAccess.chargeOrg(user("owner"), "owner")).isEqualTo("owner");
    }
}
