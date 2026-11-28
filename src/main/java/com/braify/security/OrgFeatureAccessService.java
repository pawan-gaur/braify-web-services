package com.braify.security;

import com.braify.feature.organization.model.Organization;
import com.braify.shared.TtlCache;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Server-side twin of the frontend {@code hasFeature}: an org must have the feature enabled
 * ({@code Organization.features}) and, when {@code branding.featureRoleAccess} lists roles for
 * that feature, the user's role must be among them. Platform Admins bypass both gates.
 *
 * <p>Org flags are cached for {@link #TTL} and evicted on every Organization save/delete
 * ({@code AuthCacheEvictionListener}).
 */
@Service
@RequiredArgsConstructor
public class OrgFeatureAccessService {

    public static final Duration TTL = Duration.ofSeconds(30);

    /** {@code usable} = active and not deleted (a missing {@code active} field counts as active). */
    record OrgFlags(List<String> features, Map<String, List<String>> featureRoleAccess, boolean usable, boolean mfaRequired) {}

    private final MongoTemplate mongoTemplate;
    private final TtlCache<String, Optional<OrgFlags>> cache = new TtlCache<>(TTL, 10_000);

    /** True if a user with {@code role} in {@code orgId} may use at least one of {@code anyOf}. */
    public boolean canUseAny(String orgId, String role, Collection<String> anyOf) {
        if ("PLATFORM_ADMIN".equals(role)) return true;
        if (orgId == null) return false;
        OrgFlags flags = cache.get(orgId, this::load).orElse(null);
        if (flags == null) return false;
        for (String f : anyOf) {
            if (!flags.features().contains(f)) continue;
            List<String> roles = flags.featureRoleAccess() != null ? flags.featureRoleAccess().get(f) : null;
            if (roles == null || roles.isEmpty() || roles.contains(role)) return true;
        }
        return false;
    }

    /** Org-level gate only (no role check) — for API keys, which carry their own feature list. */
    public boolean orgHasFeature(String orgId, String feature) {
        if (orgId == null) return false;
        return cache.get(orgId, this::load).map(f -> f.features().contains(feature)).orElse(false);
    }

    /**
     * False when the org is deactivated or deleted — its users can't sign in or use the API.
     * Unknown org → false; no org (Platform Admin) → true.
     */
    public boolean orgUsable(String orgId) {
        if (orgId == null) return true;
        return cache.get(orgId, this::load).map(OrgFlags::usable).orElse(false);
    }

    /** The org's own 2FA policy is REQUIRED (the platform-wide requirement is checked separately). */
    public boolean orgRequiresMfa(String orgId) {
        if (orgId == null) return false;
        return cache.get(orgId, this::load).map(OrgFlags::mfaRequired).orElse(false);
    }

    public void evict(String orgId) { if (orgId != null) cache.invalidate(orgId); }

    public void evictAll() { cache.clear(); }

    private Optional<OrgFlags> load(String orgId) {
        Query q = Query.query(Criteria.where("_id").is(orgId));
        q.fields().include("features", "branding.featureRoleAccess", "active", "deleted", "mfaPolicy");
        // Raw document: the lifecycle flags are read as stored, so an org document without an
        // "active" field is never mistaken for a deactivated one.
        org.bson.Document raw = mongoTemplate.findOne(q, org.bson.Document.class,
                mongoTemplate.getCollectionName(Organization.class));
        if (raw == null) return Optional.empty();
        Organization org = mongoTemplate.getConverter().read(Organization.class, raw);
        List<String> features = org.getFeatures() != null ? List.copyOf(org.getFeatures()) : List.of();
        Map<String, List<String>> fra = org.getBranding() != null ? org.getBranding().getFeatureRoleAccess() : null;
        boolean mfaRequired = org.getMfaPolicy() == Organization.MfaPolicy.REQUIRED;
        return Optional.of(new OrgFlags(features, fra, usable(raw), mfaRequired));
    }

    /** Active unless explicitly false; usable unless also explicitly deleted. */
    static boolean usable(org.bson.Document raw) {
        return !Boolean.FALSE.equals(raw.get("active")) && !Boolean.TRUE.equals(raw.get("deleted"));
    }
}
