package com.braify.security;

import com.braify.feature.branding.model.OrgBranding;
import com.braify.feature.organization.model.Organization;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.convert.MongoConverter;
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

    /** The service reads the raw document (lifecycle flags) and converts it (features / roles). */
    private static MongoTemplate mongoFor(Organization org, Document raw) {
        MongoTemplate mongo = mock(MongoTemplate.class);
        when(mongo.getCollectionName(Organization.class)).thenReturn("organizations");
        when(mongo.findOne(any(Query.class), eq(Document.class), eq("organizations"))).thenReturn(org == null ? null : raw);
        MongoConverter conv = mock(MongoConverter.class);
        when(conv.read(eq(Organization.class), any(Bson.class))).thenReturn(org);
        when(mongo.getConverter()).thenReturn(conv);
        return mongo;
    }

    private OrgFeatureAccessService serviceFor(Organization org) {
        return new OrgFeatureAccessService(mongoFor(org, new Document()));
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
        MongoTemplate mongo = mongoFor(org(List.of("E_SIGN"), null), new Document());
        OrgFeatureAccessService s = new OrgFeatureAccessService(mongo);
        s.canUseAny("o1", "USER", Set.of("E_SIGN"));
        s.orgHasFeature("o1", "E_SIGN");
        s.orgUsable("o1");
        verify(mongo, times(1)).findOne(any(Query.class), eq(Document.class), eq("organizations"));
        s.evict("o1");
        s.canUseAny("o1", "USER", Set.of("E_SIGN"));
        verify(mongo, times(2)).findOne(any(Query.class), eq(Document.class), eq("organizations"));
    }

    @Test
    void deactivatedOrDeletedOrgsAreNotUsable() {
        Organization o = org(List.of("E_SIGN"), null);
        assertThat(new OrgFeatureAccessService(mongoFor(o, new Document("active", false))).orgUsable("o1")).isFalse();
        assertThat(new OrgFeatureAccessService(mongoFor(o, new Document("active", true).append("deleted", true))).orgUsable("o1")).isFalse();
        assertThat(new OrgFeatureAccessService(mongoFor(o, new Document("active", true))).orgUsable("o1")).isTrue();
        assertThat(serviceFor(null).orgUsable("missing")).isFalse();
        assertThat(serviceFor(null).orgUsable(null)).isTrue();   // Platform Admin (no org)
    }

    /** Safety: an org document stored without an "active" field must never lock its users out. */
    @Test
    void missingActiveFieldCountsAsActive() {
        assertThat(OrgFeatureAccessService.usable(new Document())).isTrue();
        assertThat(OrgFeatureAccessService.usable(new Document("deleted", false))).isTrue();
    }
}
