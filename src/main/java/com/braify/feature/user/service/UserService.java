package com.braify.feature.user.service;

import org.springframework.security.access.AccessDeniedException;
import com.braify.feature.user.dto.UserRequest;
import com.braify.feature.user.dto.UserResponse;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.auth.service.EmailInviteService;
import com.braify.feature.branding.model.OrgBranding;
import com.braify.feature.organization.model.Organization;
import com.braify.feature.organization.repository.OrganizationRepository;
import com.braify.feature.quota.service.QuotaService;
import com.braify.feature.session.service.SessionService;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.shared.Feature;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Slf4j
@Service
@RequiredArgsConstructor
public class UserService {

    private final AppUserRepository    userRepository;
    private final OrganizationRepository orgRepository;
    private final PasswordEncoder      passwordEncoder;
    private final EmailInviteService   emailInviteService;
    private final AuditLogService      auditLogService;
    private final SessionService       sessionService;
    private final QuotaService         quotaService;
    private final com.braify.feature.auth.service.PasswordPolicyService passwordPolicyService;
    private final com.braify.feature.platform.service.PlatformSettingsService platformSettingsService;
    private final MongoTemplate        mongoTemplate;

    /**
     * Returns users visible to currentUser.
     * PLATFORM_ADMIN sees all; others see their org only.
     */
    /** Returns all users (active + inactive) visible to currentUser — used by the management UI. */
    public List<UserResponse> findAll(AppUser currentUser) {
        List<AppUser> users;
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN) {
            users = userRepository.findAll();
        } else {
            users = userRepository.findByOrganizationId(currentUser.getOrganizationId());
        }
        return toResponses(users);
    }

    /**
     * Full-text search across name/email.
     * PLATFORM_ADMIN may pass orgId to scope; otherwise all orgs.
     */
    public List<UserResponse> search(String q, String orgId, AppUser currentUser) {
        List<AppUser> results;
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN) {
            if (orgId != null && !orgId.isBlank()) {
                results = userRepository.searchByOrgAndQuery(q, orgId);
            } else {
                results = userRepository.searchAllByQuery(q);
            }
        } else {
            results = userRepository.searchByOrgAndQuery(q, currentUser.getOrganizationId());
        }
        return toResponses(results);
    }

    public UserResponse findById(String id, AppUser currentUser) {
        AppUser user = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(currentUser, user.getOrganizationId());
        return toResponse(user);
    }

    public UserResponse create(UserRequest req, AppUser currentUser) {
        log.info("Creating user email='{}' role='{}' by '{}'", req.getEmail(), req.getRole(), currentUser.getEmail());
        // Emails are stored lower-case and checked case-insensitively: "Jane@x.com" and "jane@x.com"
        // used to become two accounts, which then broke sign-in for both.
        String email = req.getEmail() == null ? null : req.getEmail().trim().toLowerCase(java.util.Locale.ROOT);
        if (email == null || email.isBlank()) throw new IllegalArgumentException("Email is required");
        if (!userRepository.findByEmailIgnoreCase(email).isEmpty()) {
            log.warn("User creation rejected — email already registered: '{}'", email);
            throw new IllegalStateException("A user with this email already exists: " + email);
        }

        // Role from request; falls back to the platform default when omitted.
        String roleStr = (req.getRole() != null && !req.getRole().isBlank())
                ? req.getRole()
                : platformSettingsService.getSettings().getAccess().getDefaultRole();
        AppUser.Role role = AppUser.Role.valueOf(roleStr);

        // Callers can only create roles they're allowed to assign (an Admin can't mint an Org Admin).
        if (!canAssignRole(currentUser.getRole(), role)) {
            log.warn("User creation rejected — caller='{}' ({}) may not assign role {}", currentUser.getEmail(), currentUser.getRole(), role);
            throw new AccessDeniedException("You can't create a user with the role " + role + ".");
        }

        // Determine organization
        String orgId = currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN
                ? req.getOrganizationId()
                : currentUser.getOrganizationId();

        // Enforce user quota (skipped for PLATFORM_ADMIN who have no orgId)
        quotaService.checkUserCount(orgId);

        // Use provided password or generate a random one (invite flow)
        boolean sendInvite = req.isSendInvite();
        boolean explicitPassword = req.getPassword() != null && !req.getPassword().isBlank();
        // No invitation and no password = an account nobody can ever sign in to.
        if (!sendInvite && !explicitPassword)
            throw new IllegalArgumentException("Send an invitation or set a password — otherwise the user can't sign in.");
        String rawPassword = explicitPassword ? req.getPassword() : UUID.randomUUID().toString();

        // Enforce platform password policy only for admin-provided passwords;
        // random invite placeholders are replaced by the user via the invite link.
        if (explicitPassword) passwordPolicyService.validate(rawPassword, null);

        // Force a first-login password change when the platform policy requires it
        // and the admin set an explicit password (invite flow already forces it).
        boolean forceChange = platformSettingsService.getSettings().getAccess().isForcePasswordChangeOnFirstLogin();
        boolean mustChange = sendInvite || (explicitPassword && forceChange);

        AppUser user = AppUser.builder()
                .email(email)
                .password(passwordEncoder.encode(rawPassword))
                .passwordChangedAt(explicitPassword ? java.time.LocalDateTime.now() : null)
                .firstName(req.getFirstName())
                .lastName(req.getLastName())
                .role(role)
                .organizationId(orgId)
                .active(true)
                .mustChangePassword(mustChange)
                // An admin-typed password is known to the admin → not proof of mailbox ownership.
                // (A random invite placeholder is unknown to anyone; accepting the invite sets true.)
                .passwordMailboxVerified(explicitPassword ? false : null)
                .createdBy(currentUser.getId())
                .build();
        user = userRepository.save(user);

        // Audit
        auditLogService.log(
                user.getId(), user.getEmail(),
                AuditLog.Action.CREATED, AuditLog.ResourceType.USER,
                0, null, currentUser.getEmail(), user.getOrganizationId());

        log.info("User created: id='{}' email='{}' org='{}'", user.getId(), user.getEmail(), user.getOrganizationId());

        // Send invite email asynchronously (fire-and-forget; errors are logged)
        if (sendInvite) {
            emailInviteService.sendInvite(user, currentUser.getId());
        }

        return toResponse(user);
    }

    public UserResponse update(String id, UserRequest req, AppUser currentUser) {
        log.info("Updating user id='{}' by '{}'", id, currentUser.getEmail());
        AppUser user = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(currentUser, user.getOrganizationId());
        boolean self = user.getId().equals(currentUser.getId());
        if (!self) assertCanManage(currentUser, user);

        Map<String, Object> changes = new HashMap<>();
        user.setFirstName(req.getFirstName());
        user.setLastName(req.getLastName());

        // Setting a password for someone else is a takeover vector — Platform Admin only
        // (everyone else uses Resend invite / Forgot password). Own password: the profile page,
        // which checks the current password.
        if (req.getPassword() != null && !req.getPassword().isBlank()) {
            if (self) throw new IllegalArgumentException("Change your own password from your profile.");
            if (currentUser.getRole() != AppUser.Role.PLATFORM_ADMIN)
                throw new AccessDeniedException("Only a Platform Admin can set another user's password — use Resend invite or Forgot password instead.");
            passwordPolicyService.applyNewPassword(user, req.getPassword());
            user.setPasswordMailboxVerified(false);   // known to the admin → not proof of mailbox ownership
            changes.put("password", "set by platform admin");
        }

        // Role change (was silently ignored before).
        boolean accessChanged = false;
        if (req.getRole() != null && !req.getRole().isBlank() && !req.getRole().equals(user.getRole().name())) {
            if (self) throw new IllegalArgumentException("You can't change your own role.");
            AppUser.Role newRole;
            try { newRole = AppUser.Role.valueOf(req.getRole()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("Unknown role: " + req.getRole()); }
            if (!canAssignRole(currentUser.getRole(), newRole))
                throw new AccessDeniedException("You can't give a user the role " + newRole + ".");
            if (user.getRole() == AppUser.Role.ORG_ADMIN) assertNotLastOrgAdmin(user);
            changes.put("role", Map.of("from", user.getRole().name(), "to", newRole.name()));
            user.setRole(newRole);
            accessChanged = true;
        }

        // Moving a user to another organisation — Platform Admin only.
        String newOrg = req.getOrganizationId();
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN && newOrg != null && !newOrg.isBlank()
                && !newOrg.equals(user.getOrganizationId())) {
            if (user.getRole() == AppUser.Role.ORG_ADMIN) assertNotLastOrgAdmin(user);
            if (!orgRepository.existsById(newOrg)) throw new IllegalArgumentException("Organisation not found");
            if (user.isActive()) quotaService.checkUserCount(newOrg);
            changes.put("organizationId", Map.of("from", String.valueOf(user.getOrganizationId()), "to", newOrg));
            user.setOrganizationId(newOrg);
            accessChanged = true;
        }

        UserResponse response = toResponse(userRepository.save(user));
        // New role / org takes effect on the next sign-in; end current sessions so nothing stale lingers.
        if (accessChanged) sessionService.revokeAllForUser(user.getId(), currentUser);

        auditLogService.log(
                user.getId(), user.getEmail(),
                AuditLog.Action.UPDATED, AuditLog.ResourceType.USER,
                0, changes.isEmpty() ? null : changes, currentUser.getEmail(), user.getOrganizationId());

        log.info("User '{}' updated", id);
        return response;
    }

    /**
     * Re-sends the invitation email to a user who has not yet accepted it
     * (i.e. still has {@code mustChangePassword == true}). Any previous pending
     * invite token is invalidated and a fresh 7-day token is issued.
     */
    public void resendInvite(String id, AppUser currentUser) {
        log.info("Resending invite for user id='{}' by '{}'", id, currentUser.getEmail());
        AppUser user = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(currentUser, user.getOrganizationId());
        assertCanManage(currentUser, user);

        if (!invitePending(user)) {
            throw new IllegalStateException("This user has already set a password — they can use Forgot password.");
        }

        emailInviteService.sendInvite(user, currentUser.getId());

        auditLogService.log(
                user.getId(), user.getEmail(),
                AuditLog.Action.SENT, AuditLog.ResourceType.USER,
                0, null, currentUser.getEmail(), user.getOrganizationId());
        log.info("Invite resent to '{}'", user.getEmail());
    }

    public void deactivate(String id, AppUser currentUser) {
        log.info("Deactivating user id='{}' by '{}'", id, currentUser.getEmail());
        AppUser user = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(currentUser, user.getOrganizationId());
        assertCanManage(currentUser, user);
        if (user.getRole() == AppUser.Role.ORG_ADMIN) assertNotLastOrgAdmin(user);

        user.setActive(false);
        userRepository.save(user);

        // Revoke all active sessions for the disabled user
        sessionService.revokeAllForUser(user.getId(), currentUser);

        auditLogService.log(
                user.getId(), user.getEmail(),
                AuditLog.Action.DEACTIVATED, AuditLog.ResourceType.USER,
                0, null, currentUser.getEmail(), user.getOrganizationId());
        log.info("User '{}' deactivated", id);
    }

    public void enable(String id, AppUser currentUser) {
        log.info("Enabling user id='{}' by '{}'", id, currentUser.getEmail());
        AppUser user = userRepository.findById(id)
                .orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(currentUser, user.getOrganizationId());
        assertCanManage(currentUser, user);
        // Re-enabling takes a seat again.
        if (!user.isActive()) quotaService.checkUserCount(user.getOrganizationId());

        user.setActive(true);
        userRepository.save(user);

        auditLogService.log(
                user.getId(), user.getEmail(),
                AuditLog.Action.ACTIVATED, AuditLog.ResourceType.USER,
                0, null, currentUser.getEmail(), user.getOrganizationId());
        log.info("User '{}' enabled", id);
    }

    // ── Admin recovery actions ────────────────────────────────────────────────

    /** Lost authenticator + recovery codes: clear 2FA (re-enrol at next sign-in if required) and sign out. */
    public void resetMfa(String id, AppUser caller) {
        AppUser user = manageable(id, caller);
        user.setMfaEnabled(false);
        user.setMfaSecret(null);
        user.setMfaPendingSecret(null);
        user.setMfaRecoveryCodes(new java.util.ArrayList<>());
        user.setMfaEnrolledAt(null);
        userRepository.save(user);
        sessionService.revokeAllForUser(user.getId(), caller);
        auditLogService.log(user.getId(), user.getEmail(), AuditLog.Action.MFA_DISABLED, AuditLog.ResourceType.USER,
                0, Map.of("by", "admin reset"), caller.getEmail(), user.getOrganizationId());
    }

    /** Lifts a lockout from too many wrong passwords. */
    public void unlock(String id, AppUser caller) {
        AppUser user = manageable(id, caller);
        user.setFailedLoginAttempts(0);
        user.setMfaFailedAttempts(0);
        user.setLockedUntil(null);
        userRepository.save(user);
        auditLogService.log(user.getId(), user.getEmail(), AuditLog.Action.UPDATED, AuditLog.ResourceType.USER,
                0, Map.of("action", "unlocked"), caller.getEmail(), user.getOrganizationId());
    }

    /** Ends all of a user's sessions (lost device, suspected compromise). @return sessions ended */
    public int signOutEverywhere(String id, AppUser caller) {
        AppUser user = manageable(id, caller);
        int n = sessionService.revokeAllForUser(user.getId(), "Signed out by an administrator");
        auditLogService.log(user.getId(), user.getEmail(), AuditLog.Action.SESSION_REVOKED, AuditLog.ResourceType.USER,
                0, Map.of("sessionsEnded", n), caller.getEmail(), user.getOrganizationId());
        return n;
    }

    /**
     * Offboarding: moves a user's e-sign documents and bulk batches to a colleague in the same org,
     * who becomes their creator (and so can open the PDFs — PDF access is limited to the signing
     * flow, so without this nobody could open a leaver's signed contracts). Org Admin / Platform
     * Admin only. @return counts moved
     */
    public Map<String, Long> transferEsignOwnership(String fromId, String toId, AppUser caller) {
        if (caller.getRole() != AppUser.Role.PLATFORM_ADMIN && caller.getRole() != AppUser.Role.ORG_ADMIN)
            throw new AccessDeniedException("Only an Org Admin can transfer documents.");
        if (toId == null || toId.isBlank() || toId.equals(fromId))
            throw new IllegalArgumentException("Choose a different colleague to receive the documents.");
        AppUser from = userRepository.findById(fromId).orElseThrow(() -> new RuntimeException("User not found"));
        AppUser to   = userRepository.findById(toId).orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(caller, from.getOrganizationId());
        if (from.getOrganizationId() == null || !from.getOrganizationId().equals(to.getOrganizationId()))
            throw new IllegalArgumentException("Documents can only move to someone in the same organisation.");
        if (!to.isActive() || to.getRole() == AppUser.Role.SIGNER)
            throw new IllegalArgumentException("The receiving user must be an active member of the organisation.");

        Query byCreator = Query.query(Criteria.where("createdBy").is(fromId).and("orgId").is(from.getOrganizationId()));
        org.springframework.data.mongodb.core.query.Update move =
                new org.springframework.data.mongodb.core.query.Update().set("createdBy", toId);
        long docs    = mongoTemplate.updateMulti(byCreator, move, com.braify.feature.esign.model.ESignDocument.class).getModifiedCount();
        long batches = mongoTemplate.updateMulti(byCreator, move, com.braify.feature.esign.model.ESignBulkBatch.class).getModifiedCount();

        auditLogService.log(from.getId(), from.getEmail(), AuditLog.Action.UPDATED, AuditLog.ResourceType.USER, 0,
                Map.of("action", "esign ownership transferred", "to", to.getEmail(), "documents", docs, "batches", batches),
                caller.getEmail(), from.getOrganizationId());
        log.info("Transferred {} e-sign document(s) and {} batch(es) from '{}' to '{}'", docs, batches, from.getEmail(), to.getEmail());
        return Map.of("documents", docs, "batches", batches);
    }

    private AppUser manageable(String id, AppUser caller) {
        AppUser user = userRepository.findById(id).orElseThrow(() -> new RuntimeException("User not found"));
        assertSameOrg(caller, user.getOrganizationId());
        assertCanManage(caller, user);
        return user;
    }

    /** Invited but never set a password (vs. mustChangePassword from an expired / admin-set password). */
    public static boolean invitePending(AppUser u) {
        return u.isMustChangePassword() && u.getPasswordChangedAt() == null;
    }

    /**
     * Which roles a caller may give out (on create or role change). An Org Admin may appoint
     * co-Org Admins; an Admin only Users; a Platform Admin anything.
     */
    static boolean canAssignRole(AppUser.Role caller, AppUser.Role role) {
        if (caller == null || role == null) return false;
        return switch (caller) {
            case PLATFORM_ADMIN -> true;
            case ORG_ADMIN      -> role == AppUser.Role.ORG_ADMIN || role == AppUser.Role.ADMIN || role == AppUser.Role.USER;
            case ADMIN          -> role == AppUser.Role.USER;
            default             -> false;
        };
    }

    /**
     * Whether {@code caller} may edit / enable / disable {@code target}: Platform Admin anyone;
     * Org Admin anyone in their org including other Org Admins (an org must be able to remove a
     * departed owner); others only lower ranks. Never yourself.
     */
    static boolean canManage(AppUser caller, AppUser target) {
        if (caller.getRole() == AppUser.Role.PLATFORM_ADMIN) return true;
        if (caller.getId() != null && caller.getId().equals(target.getId())) return false;
        if (target.getRole() == AppUser.Role.PLATFORM_ADMIN) return false;
        if (caller.getRole() == AppUser.Role.ORG_ADMIN) return true;
        return roleRank(target.getRole()) < roleRank(caller.getRole());
    }

    private void assertCanManage(AppUser caller, AppUser target) {
        if (canManage(caller, target)) return;
        if (caller.getId() != null && caller.getId().equals(target.getId()))
            throw new IllegalArgumentException("You can't change your own account here.");
        throw new AccessDeniedException("You don't have permission to manage this user.");
    }

    /** An organisation must keep at least one active Org Admin. */
    private void assertNotLastOrgAdmin(AppUser orgAdmin) {
        if (orgAdmin.getOrganizationId() == null || !orgAdmin.isActive()) return;
        long active = userRepository.countByOrganizationIdAndRoleAndActiveTrue(orgAdmin.getOrganizationId(), AppUser.Role.ORG_ADMIN);
        if (active <= 1) throw new IllegalStateException("This is the organisation's only Org Admin. Make someone else Org Admin first.");
    }

    private static int roleRank(AppUser.Role role) {
        return switch (role) {
            case PLATFORM_ADMIN -> 4;
            case ORG_ADMIN      -> 3;
            case ADMIN          -> 2;
            case USER           -> 1;
            case SIGNER         -> 0;   // e-sign recipient — outranks no one
        };
    }

    private void assertSameOrg(AppUser currentUser, String targetOrgId) {
        if (currentUser.getRole() == AppUser.Role.PLATFORM_ADMIN) return;
        if (!currentUser.getOrganizationId().equals(targetOrgId)) {
            throw new AccessDeniedException("Access denied: different organization");
        }
    }

    /**
     * List variant of {@link #toResponse}: loads each distinct organisation ONCE (projected to
     * the fields toResponse reads) instead of one full-document findById per user.
     */
    private List<UserResponse> toResponses(List<AppUser> users) {
        Set<String> orgIds = new HashSet<>();
        for (AppUser u : users) if (u.getOrganizationId() != null) orgIds.add(u.getOrganizationId());
        Map<String, Organization> orgs = new HashMap<>();
        if (!orgIds.isEmpty()) {
            Query q = Query.query(Criteria.where("_id").in(orgIds));
            q.fields().include("name", "features",
                    "branding.featureRoleAccess", "branding.primaryColor", "branding.accentColor");
            for (Organization o : mongoTemplate.find(q, Organization.class)) orgs.put(o.getId(), o);
        }
        return users.stream()
                .map(u -> toResponse(u, u.getOrganizationId() != null ? orgs.get(u.getOrganizationId()) : null))
                .toList();
    }

    public UserResponse toResponse(AppUser u) {
        Organization org = u.getOrganizationId() != null
                ? orgRepository.findById(u.getOrganizationId()).orElse(null)
                : null;
        return toResponse(u, org);
    }

    /** @param org the user's organisation (only name, features and branding colours/featureRoleAccess are read), or null */
    private UserResponse toResponse(AppUser u, Organization org) {
        // PLATFORM_ADMIN bypasses feature and role restrictions — return all keys
        boolean isPlatformAdmin = u.getRole() == AppUser.Role.PLATFORM_ADMIN;

        String orgName = org != null ? org.getName() : null;

        List<String> features = isPlatformAdmin
                ? Feature.allKeys()
                : (org != null && org.getFeatures() != null ? org.getFeatures() : List.of());

        // Pull branding fields (null-safe) — Platform Admin gets no restrictions
        OrgBranding branding = (org != null) ? org.getBranding() : null;

        Map<String, List<String>> featureRoleAccess = (!isPlatformAdmin && branding != null)
                ? branding.getFeatureRoleAccess()
                : null;

        String primaryColor = branding != null ? branding.getPrimaryColor() : null;
        String accentColor  = branding != null ? branding.getAccentColor()  : null;

        return UserResponse.builder()
                .id(u.getId())
                .email(u.getEmail())
                .firstName(u.getFirstName())
                .lastName(u.getLastName())
                .role(u.getRole().name())
                .organizationId(u.getOrganizationId())
                .organizationName(orgName)
                .active(u.isActive())
                .mustChangePassword(u.isMustChangePassword())
                .invitePending(invitePending(u))
                .profilePicture(u.avatarUrl())
                .bio(u.getBio())
                .createdAt(u.getCreatedAt())
                .updatedAt(u.getUpdatedAt())
                .features(features)
                .featureRoleAccess(featureRoleAccess)
                .primaryColor(primaryColor)
                .accentColor(accentColor)
                .build();
    }
}
