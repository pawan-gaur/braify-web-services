package com.braify.feature.sharing.service;

import com.braify.feature.sharing.model.SharedTemplate;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Optional;

/**
 * What a VIEW / USE share lets the receiving organisation do with someone else's template:
 * <ul>
 *   <li>VIEW — open and preview it (no generation / sending, no version history, no edits);</li>
 *   <li>USE  — also generate PDFs / send emails from it, charged to the receiving org.</li>
 * </ul>
 * EDIT shares work through a fork in the receiving org and need nothing here. Kept free of the
 * template services so they can depend on it without a cycle.
 */
@Component
@RequiredArgsConstructor
public class SharedTemplateAccess {

    private final MongoTemplate mongoTemplate;

    /** The strongest ACTIVE VIEW/USE grant of {@code templateId} to {@code orgId}, if any. */
    public Optional<SharedTemplate.Permission> grant(String templateId, SharedTemplate.TemplateType type, String orgId) {
        if (templateId == null || orgId == null) return Optional.empty();
        Query q = Query.query(Criteria.where("templateId").is(templateId)
                .and("targetOrgId").is(orgId)
                .and("status").is(SharedTemplate.Status.ACTIVE)
                .and("permission").in(SharedTemplate.Permission.VIEW, SharedTemplate.Permission.USE));
        List<SharedTemplate> shares = mongoTemplate.find(q, SharedTemplate.class);
        if (shares.isEmpty()) return Optional.empty();
        boolean use = shares.stream().anyMatch(s -> s.getPermission() == SharedTemplate.Permission.USE);
        if (type != null && shares.stream().noneMatch(s -> s.getTemplateType() == null || s.getTemplateType() == type))
            return Optional.empty();
        return Optional.of(use ? SharedTemplate.Permission.USE : SharedTemplate.Permission.VIEW);
    }

    /** True when the user owns the template (or is a Platform Admin). */
    public static boolean owns(AppUser user, String ownerOrgId) {
        return user.getRole() == AppUser.Role.PLATFORM_ADMIN
                || (ownerOrgId != null && ownerOrgId.equals(user.getOrganizationId()));
    }

    /** Owner / Platform Admin, or a USE share — otherwise 403. */
    public void requireUse(String templateId, SharedTemplate.TemplateType type, String ownerOrgId, AppUser user) {
        if (owns(user, ownerOrgId)) return;
        if (grant(templateId, type, user.getOrganizationId()).orElse(null) != SharedTemplate.Permission.USE)
            throw new AccessDeniedException("This template was shared with view-only access.");
    }

    /** The org whose quota, branding and email provider apply: the caller's for a shared template. */
    public static String chargeOrg(AppUser user, String ownerOrgId) {
        return owns(user, ownerOrgId) || user.getOrganizationId() == null ? ownerOrgId : user.getOrganizationId();
    }
}
