package com.braify.security;

import com.braify.feature.branding.model.OrgBranding;
import com.braify.feature.organization.model.Organization;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class OrgFeatureAccessServiceTest {

    private OrgFeatureAccessService serviceFor(Organization org) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.findOne(any(Query.class), eq(Organization.class))).thenReturn(org);
        return new OrgFeatureAccessService(mongo);
    }

    private static Organization org(List<String> features, Map<String, List<String>> roleAccess) {
        Organization o = new Organization();
        o.setFeatures(features);
        if (roleAccess != null) {
            OrgBranding b = new OrgBranding();
            b.setFeatureRoleAccess(roleAccess);
            o.setBranding(b);
        }
        return o;
    }

    @Test
    void platformAdminBypasses() {
        assertThat(serviceFor(null).canUseAny(null, "PLATFORM_ADMIN", Set.of("E_SIGN"))).isTrue();
    }

    @Test
    void featureMustBeEnabledForTheOrg() {
        OrgFeatureAccessService s = serviceFor(org(List.of("PDF_TEMPLATES"), null));
        assertThat(s.canUseAny("o1", "USER", Set.of("PDF_TEMPLATES"))).isTrue();
        assertThat(s.canUseAny("o1", "USER", Set.of("E_SIGN"))).isFalse();
        assertThat(s.canUseAny("o1", "USER", Set.of("E_SIGN", "PDF_TEMPLATES"))).isTrue();   // any of
    }

    @Test
    void roleRestrictionsApplyOnlyWhenConfigured() {
        OrgFeatureAccessService s = serviceFor(org(List.of("E_SIGN", "PDF_TEMPLATES"),
                Map.of("E_SIGN", List.of("ORG_ADMIN", "ADMIN"), "PDF_TEMPLATES", List.of())));
        assertThat(s.canUseAny("o1", "ADMIN", Set.of("E_SIGN"))).isTrue();
        assertThat(s.canUseAny("o1", "USER", Set.of("E_SIGN"))).isFalse();
        assertThat(s.canUseAny("o1", "USER", Set.of("PDF_TEMPLATES"))).isTrue();   // empty list = everyone
    }

    @Test
    void unknownOrgOrNoOrgIsDenied() {
        assertThat(serviceFor(null).canUseAny("missing", "ORG_ADMIN", Set.of("E_SIGN"))).isFalse();
        assertThat(serviceFor(null).canUseAny(null, "ORG_ADMIN", Set.of("E_SIGN"))).isFalse();
    }

    @Test
    void orgLookupsAreCached() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.findOne(any(Query.class), eq(Organization.class))).thenReturn(org(List.of("E_SIGN"), null));
        OrgFeatureAccessService s = new OrgFeatureAccessService(mongo);
        s.canUseAny("o1", "USER", Set.of("E_SIGN"));
        s.orgHasFeature("o1", "E_SIGN");
        verify(mongo, times(1)).findOne(any(Query.class), eq(Organization.class));
        s.evict("o1");
        s.canUseAny("o1", "USER", Set.of("E_SIGN"));
        verify(mongo, times(2)).findOne(any(Query.class), eq(Organization.class));
    }
}
