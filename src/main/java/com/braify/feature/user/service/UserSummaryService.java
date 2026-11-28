package com.braify.feature.user.service;

import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.email.model.EmailTemplate;
import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.pdf.model.Template;
import com.braify.feature.session.model.UserSession;
import com.braify.feature.user.dto.UserSummaryResponse;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.shared.Feature;
import com.braify.shared.TemplateType;
import lombok.RequiredArgsConstructor;
import org.bson.Document;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.aggregation.Aggregation;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Builds the profile overview ({@link UserSummaryResponse}) with the same visibility rules as the
 * underlying lists, so the profile never shows more than the viewer could already open:
 * <ul>
 *   <li>the user itself — same org (Platform Admin: anyone);</li>
 *   <li>e-sign documents — self, Platform Admin, or an Org Admin of the same org (as the e-sign list);</li>
 *   <li>activity — as the audit log: Admins don't see Org Admins' entries.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
public class UserSummaryService {

    static final int RECENT_DOCS = 5;
    static final int RECENT_ACTIVITY = 15;

    private static final Set<ESignDocument.Status> AWAITING = Set.of(
            ESignDocument.Status.PENDING, ESignDocument.Status.IN_REVIEW, ESignDocument.Status.PARTIALLY_SIGNED);
    private static final Set<ESignDocument.Status> DONE = Set.of(
            ESignDocument.Status.SIGNED, ESignDocument.Status.COMPLETED);
    private static final Set<ESignDocument.Status> CLOSED = Set.of(
            ESignDocument.Status.EXPIRED, ESignDocument.Status.CANCELLED);

    private final AppUserRepository userRepository;
    private final MongoTemplate     mongoTemplate;

    public UserSummaryResponse forUser(String userId, AppUser viewer) {
        AppUser target = userRepository.findById(userId)
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (!canView(viewer, target)) throw new AccessDeniedException("Access denied: different organization");
        return build(target, viewer);
    }

    public UserSummaryResponse forSelf(AppUser me) {
        return build(me, me);
    }

    // ── Visibility ────────────────────────────────────────────────────────────

    static boolean canView(AppUser viewer, AppUser target) {
        if (viewer.getRole() == AppUser.Role.PLATFORM_ADMIN || viewer.getId().equals(target.getId())) return true;
        return viewer.getOrganizationId() != null && viewer.getOrganizationId().equals(target.getOrganizationId());
    }

    static boolean canSeeDocuments(AppUser viewer, AppUser target) {
        if (viewer.getRole() == AppUser.Role.PLATFORM_ADMIN || viewer.getId().equals(target.getId())) return true;
        return viewer.getRole() == AppUser.Role.ORG_ADMIN && canView(viewer, target);
    }

    static boolean canSeeActivity(AppUser viewer, AppUser target) {
        if (viewer.getRole() == AppUser.Role.PLATFORM_ADMIN || viewer.getId().equals(target.getId())) return true;
        if (!canView(viewer, target)) return false;
        return switch (viewer.getRole()) {
            case ORG_ADMIN -> true;
            case ADMIN     -> target.getRole() == AppUser.Role.ADMIN || target.getRole() == AppUser.Role.USER;
            default        -> false;
        };
    }

    // ── Build ─────────────────────────────────────────────────────────────────

    private UserSummaryResponse build(AppUser target, AppUser viewer) {
        String uid = target.getId();
        UserSummaryResponse.UserSummaryResponseBuilder out = UserSummaryResponse.builder()
                .features(featuresOf(target))
                .mfaEnabled(target.isMfaEnabled())
                .mfaEnrolledAt(target.getMfaEnrolledAt())
                .passwordChangedAt(target.getPasswordChangedAt())
                .lockedUntil(target.getLockedUntil() != null && target.getLockedUntil().isAfter(LocalDateTime.now())
                        ? target.getLockedUntil() : null)
                .pdfTemplates(countTemplates(Template.class, uid))
                .emailTemplates(countTemplates(EmailTemplate.class, uid));

        sessions(uid, out);

        if (canSeeDocuments(viewer, target)) {
            out.esign(esignStats(uid));
            out.recentDocuments(recentDocuments(uid));
        }
        if (canSeeActivity(viewer, target)) out.recentActivity(recentActivity(uid));
        return out.build();
    }

    private List<String> featuresOf(AppUser u) {
        if (u.getRole() == AppUser.Role.PLATFORM_ADMIN) return Feature.allKeys();
        if (u.getOrganizationId() == null) return List.of();
        Query q = Query.query(Criteria.where("_id").is(u.getOrganizationId()));
        q.fields().include("features");
        Organization org = mongoTemplate.findOne(q, Organization.class);
        return org != null && org.getFeatures() != null ? org.getFeatures() : List.of();
    }

    private long countTemplates(Class<?> type, String uid) {
        return mongoTemplate.count(Query.query(Criteria.where("createdBy").is(uid)
                .and("deleted").is(false).and("type").ne(TemplateType.INTERNAL)), type);
    }

    private void sessions(String uid, UserSummaryResponse.UserSummaryResponseBuilder out) {
        LocalDateTime now = LocalDateTime.now();
        out.activeSessions(mongoTemplate.count(Query.query(Criteria.where("userId").is(uid)
                .and("active").is(true).and("expiresAt").gt(now)), UserSession.class));
        out.lastLoginAt(newest(uid, "createdAt"));
        out.lastActiveAt(newest(uid, "lastUsedAt"));
    }

    private LocalDateTime newest(String uid, String field) {
        Query q = Query.query(Criteria.where("userId").is(uid).and(field).ne(null))
                .with(Sort.by(Sort.Direction.DESC, field)).limit(1);
        q.fields().include(field);
        UserSession s = mongoTemplate.findOne(q, UserSession.class);
        if (s == null) return null;
        return "createdAt".equals(field) ? s.getCreatedAt() : s.getLastUsedAt();
    }

    private UserSummaryResponse.ESignStats esignStats(String uid) {
        Aggregation agg = Aggregation.newAggregation(
                Aggregation.match(Criteria.where("createdBy").is(uid)),
                Aggregation.group("status").count().as("n"));
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (Document d : mongoTemplate.aggregate(agg, ESignDocument.class, Document.class).getMappedResults()) {
            Object status = d.get("_id");
            byStatus.put(status != null ? status.toString() : ESignDocument.Status.DRAFT.name(),
                    ((Number) d.get("n")).longValue());
        }
        return toStats(byStatus);
    }

    static UserSummaryResponse.ESignStats toStats(Map<String, Long> byStatus) {
        long total = 0, drafts = 0, awaiting = 0, done = 0, closed = 0;
        for (Map.Entry<String, Long> e : byStatus.entrySet()) {
            long n = e.getValue();
            total += n;
            ESignDocument.Status s;
            try { s = ESignDocument.Status.valueOf(e.getKey()); } catch (IllegalArgumentException ex) { continue; }
            if (s == ESignDocument.Status.DRAFT) drafts += n;
            else if (AWAITING.contains(s)) awaiting += n;
            else if (DONE.contains(s)) done += n;
            else if (CLOSED.contains(s)) closed += n;
        }
        return UserSummaryResponse.ESignStats.builder()
                .total(total).drafts(drafts).awaiting(awaiting).completed(done).closed(closed)
                .byStatus(byStatus).build();
    }

    private List<UserSummaryResponse.RecentDocument> recentDocuments(String uid) {
        Query q = Query.query(Criteria.where("createdBy").is(uid))
                .with(Sort.by(Sort.Direction.DESC, "createdAt")).limit(RECENT_DOCS);
        q.fields().include("title", "status", "clientName", "signatories.email", "createdAt");
        return mongoTemplate.find(q, ESignDocument.class).stream()
                .map(d -> UserSummaryResponse.RecentDocument.builder()
                        .id(d.getId())
                        .title(d.getTitle())
                        .status(d.getStatus() != null ? d.getStatus().name() : null)
                        .clientName(d.getClientName())
                        .signatories(d.getSignatories() != null ? d.getSignatories().size() : 0)
                        .createdAt(d.getCreatedAt())
                        .build())
                .toList();
    }

    private List<UserSummaryResponse.ActivityItem> recentActivity(String uid) {
        Query q = Query.query(Criteria.where("performedByUserId").is(uid))
                .with(Sort.by(Sort.Direction.DESC, "timestamp")).limit(RECENT_ACTIVITY);
        q.fields().include("action", "resourceType", "templateName", "outcome", "timestamp");
        return mongoTemplate.find(q, AuditLog.class).stream()
                .map(a -> UserSummaryResponse.ActivityItem.builder()
                        .id(a.getId())
                        .action(a.getAction() != null ? a.getAction().name() : null)
                        .resourceType(a.getResourceType() != null ? a.getResourceType().name() : null)
                        .resourceName(a.getTemplateName())
                        .outcome(a.getOutcome() != null ? a.getOutcome().name() : null)
                        .timestamp(a.getTimestamp())
                        .build())
                .toList();
    }
}
