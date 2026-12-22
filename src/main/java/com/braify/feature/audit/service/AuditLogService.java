package com.braify.feature.audit.service;

import com.braify.config.RequestLoggingFilter;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.audit.model.AuditLog;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.feature.audit.repository.AuditLogRepository;
import com.braify.security.UserDetailsImpl;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.*;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.*;

@Slf4j
@Service
@RequiredArgsConstructor
public class AuditLogService {

    private final AuditLogRepository auditLogRepository;
    private final AppUserRepository  userRepository;
    private final MongoTemplate      mongoTemplate;

    /**
     * Current hashing scheme: full-record + append-only chain.
     * <ul>
     *   <li>v2 hashed {@code LocalDateTime.now()} at microsecond precision, but Mongo stores
     *       milliseconds — so no v2 entry could ever be re-verified (every nightly check reported
     *       the whole chain as broken). v2 entries are now counted as {@code legacyUnverified}.</li>
     *   <li>v3 truncated to milliseconds, but {@code AuditLog.timestamp} was still {@code @CreatedDate},
     *       so Mongo auditing replaced it with a later {@code now()} on save — still unverifiable.</li>
     *   <li>v4: no auditing annotation; the millisecond timestamp set here is what gets stored, and
     *       date values inside {@code changes} are canonicalised to epoch millis (Mongo stores them
     *       as BSON dates). A new chain starts at the first v4 entry.</li>
     * </ul>
     */
    static final int HASH_VERSION = 4;

    /** Serialises the {@code changes} map deterministically (sorted keys) for hashing. */
    private static final ObjectMapper HASH_MAPPER =
            new ObjectMapper().configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true);

    /** Serialises this JVM's chain writes (fewer compare-and-set retries); the DB head guards across JVMs. */
    private final Object chainLock = new Object();

    /**
     * The chain head (hash + timestamp of the newest entry) lives in the database, advanced with an
     * atomic compare-and-set before each entry is saved. Every app process — a second server, a
     * restart overlapping the old one, a local backend pointed at the same database — therefore
     * links to the true previous entry; an in-memory head could not see the others' writes.
     */
    static final String CHAIN_HEAD_COLLECTION = "audit_chain_head";
    static final String CHAIN_HEAD_ID = "v" + HASH_VERSION;
    static final int MAX_CHAIN_ATTEMPTS = 20;

    /** Hash and timestamp (epoch millis) of the newest chain entry. */
    record ChainHead(String hash, long timestampMillis) {}

    // ── Severity mapping ──────────────────────────────────────────────────────

    private static final Set<AuditLog.Action> CRITICAL_ACTIONS = Set.of(
            AuditLog.Action.DEACTIVATED,
            AuditLog.Action.SESSION_REVOKED,
            AuditLog.Action.FEATURES_UPDATED,
            AuditLog.Action.SUBSCRIPTION_CHANGED,
            AuditLog.Action.QUOTA_EXCEEDED,
            AuditLog.Action.API_KEY_REVOKED,
            AuditLog.Action.API_KEY_TOGGLED,
            AuditLog.Action.PLATFORM_SETTINGS_UPDATED
    );
    private static final Set<AuditLog.Action> WARNING_ACTIONS = Set.of(
            AuditLog.Action.DELETED,
            AuditLog.Action.CANCELLED,
            AuditLog.Action.PASSWORD_CHANGED,
            AuditLog.Action.TEMPLATE_SHARED,
            AuditLog.Action.TEMPLATE_UNSHARED,
            AuditLog.Action.API_KEY_CREATED,
            AuditLog.Action.LOGOUT
    );

    private static AuditLog.Severity resolveSeverity(AuditLog.Action action) {
        if (action == null)                     return AuditLog.Severity.INFO;
        if (CRITICAL_ACTIONS.contains(action))  return AuditLog.Severity.CRITICAL;
        if (WARNING_ACTIONS.contains(action))   return AuditLog.Severity.WARNING;
        return AuditLog.Severity.INFO;
    }

    // ── SHA-256 integrity hash ────────────────────────────────────────────────

    /**
     * v2 tamper-evidence hash: SHA-256 over ALL material fields plus the
     * {@code previousHash}. Covering every field means any single-record edit is
     * detectable; including previousHash chains records so deletions / insertions /
     * reordering are detectable too.
     */
    static String computeHash(AuditLog e) {
        String payload = String.join("|",
                nullSafe(e.getTemplateId()),
                nullSafe(e.getTemplateName()),
                e.getAction()       != null ? e.getAction().name()       : "",
                e.getResourceType() != null ? e.getResourceType().name() : "",
                String.valueOf(e.getVersionNumber()),
                nullSafe(e.getPerformedByUserId()),
                nullSafe(e.getPerformedBy()),
                nullSafe(e.getPerformedByRole()),
                nullSafe(e.getOrganizationId()),
                e.getTimestamp()    != null ? e.getTimestamp().toString() : "",
                changesJson(e.getChanges()),
                e.getSeverity()     != null ? e.getSeverity().name()     : "",
                e.getOutcome()      != null ? e.getOutcome().name()      : "",
                nullSafe(e.getFailureReason()),
                nullSafe(e.getIpAddress()),
                nullSafe(e.getUserAgent()),
                nullSafe(e.getSessionId()),
                nullSafe(e.getReason()),
                nullSafe(e.getPreviousHash())
        );
        try {
            MessageDigest md   = MessageDigest.getInstance("SHA-256");
            byte[]        hash = md.digest(payload.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb   = new StringBuilder(64);
            for (byte b : hash) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception ex) {
            return null; // NoSuchAlgorithmException — should never happen for SHA-256
        }
    }

    /**
     * Timestamp for the next chain entry: millisecond precision (what Mongo stores, so the hashed
     * value survives the round trip) and never earlier than the previous entry (the verifier walks
     * the chain in timestamp order).
     */
    static LocalDateTime chainTimestamp(LocalDateTime now, LocalDateTime previous) {
        LocalDateTime ts = now.truncatedTo(ChronoUnit.MILLIS);
        // Strictly after the previous entry: with several writers, equal timestamps would be ordered
        // by _id, which isn't chain order across processes.
        return previous != null && !ts.isAfter(previous) ? previous.truncatedTo(ChronoUnit.MILLIS).plusNanos(1_000_000) : ts;
    }

    /**
     * Deterministic JSON of the changes map. Canonicalised via {@code convertValue} so
     * that POJO values (e.g. the platform-settings diff at write time) and the Mongo
     * sub-document Maps (at verify time) normalise to the same tree, then sorted by key.
     * This keeps the hash reproducible across write and verification.
     */
    static String changesJson(Map<String, Object> changes) {
        if (changes == null || changes.isEmpty()) return "";
        try { return HASH_MAPPER.writeValueAsString(HASH_MAPPER.convertValue(canonical(changes), Object.class)); }
        catch (Exception ex) { return String.valueOf(changes); }
    }

    /**
     * Rewrites values whose in-memory form differs from what comes back from Mongo: dates and
     * times (stored as BSON dates, read back as {@link Date}) become epoch millis (same zone rule
     * as Spring Data's converters), BigDecimal (stored as a string) its plain string, ObjectId its hex.
     * Maps and collections are walked; anything else is left for Jackson.
     */
    private static Object canonical(Object v) {
        if (v == null) return null;
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new TreeMap<>();
            m.forEach((k, val) -> out.put(String.valueOf(k), canonical(val)));
            return out;
        }
        if (v instanceof Collection<?> c) return c.stream().map(AuditLogService::canonical).toList();
        if (v instanceof Object[] a)      return Arrays.stream(a).map(AuditLogService::canonical).toList();
        if (v instanceof Date d)          return d.getTime();
        if (v instanceof java.time.Instant i)        return i.toEpochMilli();
        // Same zone rule as Spring Data's JSR-310 converters (system default; UTC on the servers)
        if (v instanceof LocalDateTime t)            return t.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        if (v instanceof LocalDate d)                return d.atStartOfDay(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
        if (v instanceof java.time.OffsetDateTime t) return t.toInstant().toEpochMilli();
        if (v instanceof java.time.ZonedDateTime t)  return t.toInstant().toEpochMilli();
        if (v instanceof java.math.BigDecimal b)     return b.toPlainString();
        if (v instanceof org.bson.types.ObjectId o)  return o.toHexString();
        if (v instanceof Enum<?> e)                  return e.name();
        return v;
    }

    private static String nullSafe(String s) { return s != null ? s : ""; }

    /**
     * Links the entry into the append-only hash chain (under {@link #chainLock} so the
     * linkage stays consistent under concurrent writes), computes the v2 integrity hash,
     * and persists. Called by both {@code persist} and {@code persistByUser}.
     */
    private AuditLog finalizeAndSave(AuditLog entry) {
        synchronized (chainLock) {
            for (int attempt = 0; attempt < MAX_CHAIN_ATTEMPTS; attempt++) {
                ChainHead head = readChainHead();
                LocalDateTime previous = head.timestampMillis() > 0 ? fromMillis(head.timestampMillis()) : null;
                // Stamp, link and hash, then claim the head; only the writer whose claim succeeds saves.
                entry.setTimestamp(chainTimestamp(LocalDateTime.now(), previous));
                entry.setPreviousHash(head.hash());
                entry.setHashVersion(HASH_VERSION);
                entry.setIntegrityHash(computeHash(entry));
                if (!advanceChainHead(head, entry)) continue;   // another writer got there first — relink
                try {
                    return auditLogRepository.save(entry);
                } catch (RuntimeException e) {
                    rollbackChainHead(head, entry);
                    throw e;
                }
            }
            throw new IllegalStateException("Audit log is busy — could not append after " + MAX_CHAIN_ATTEMPTS + " attempts");
        }
    }

    /** The head from the database; seeded once from the newest existing entry when missing. */
    ChainHead readChainHead() {
        org.bson.Document d = mongoTemplate.findById(CHAIN_HEAD_ID, org.bson.Document.class, CHAIN_HEAD_COLLECTION);
        if (d == null) {
            AuditLog top = auditLogRepository.findTopByHashVersionOrderByTimestampDescIdDesc(HASH_VERSION).orElse(null);
            String hash = top != null && top.getIntegrityHash() != null ? top.getIntegrityHash() : "";
            long ts = top != null && top.getTimestamp() != null ? toMillis(top.getTimestamp()) : 0L;
            try {
                mongoTemplate.upsert(Query.query(Criteria.where("_id").is(CHAIN_HEAD_ID)),
                        new Update().setOnInsert("hash", hash).setOnInsert("ts", ts), CHAIN_HEAD_COLLECTION);
            } catch (org.springframework.dao.DuplicateKeyException ignored) {
                // another process seeded it first
            }
            d = mongoTemplate.findById(CHAIN_HEAD_ID, org.bson.Document.class, CHAIN_HEAD_COLLECTION);
            if (d == null) return new ChainHead(hash, ts);
        }
        Object ts = d.get("ts");
        return new ChainHead(d.getString("hash") != null ? d.getString("hash") : "", ts instanceof Number n ? n.longValue() : 0L);
    }

    /** Compare-and-set: moves the head to {@code entry} only if it is still {@code expected}. */
    boolean advanceChainHead(ChainHead expected, AuditLog entry) {
        return mongoTemplate.updateFirst(
                Query.query(Criteria.where("_id").is(CHAIN_HEAD_ID).and("hash").is(expected.hash())),
                new Update().set("hash", entry.getIntegrityHash()).set("ts", toMillis(entry.getTimestamp())),
                CHAIN_HEAD_COLLECTION).getModifiedCount() > 0;
    }

    /** The save failed after the head moved: put it back (unless someone has already linked on top). */
    private void rollbackChainHead(ChainHead previous, AuditLog entry) {
        try {
            mongoTemplate.updateFirst(
                    Query.query(Criteria.where("_id").is(CHAIN_HEAD_ID).and("hash").is(entry.getIntegrityHash())),
                    new Update().set("hash", previous.hash()).set("ts", previous.timestampMillis()), CHAIN_HEAD_COLLECTION);
        } catch (Exception e) {
            log.warn("Could not roll back the audit chain head after a failed save: {}", e.getMessage());
        }
    }

    private static long toMillis(LocalDateTime t) {
        return t.atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
    }

    private static LocalDateTime fromMillis(long ms) {
        return LocalDateTime.ofInstant(java.time.Instant.ofEpochMilli(ms), java.time.ZoneId.systemDefault());
    }

    /** Current session id (JWT jti) for the active request, if any — for correlation. */
    private static String extractSessionId() {
        try {
            var attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs == null) return null;
            Object jti = attrs.getRequest().getAttribute(RequestLoggingFilter.SESSION_ID_ATTR);
            return jti != null ? jti.toString() : null;
        } catch (Exception e) { return null; }
    }

    /** The authenticated {@link AppUser} when its email equals {@code email}, else null. */
    private static AppUser currentPrincipalUser(String email) {
        try {
            var auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.getPrincipal() instanceof UserDetailsImpl ud
                    && ud.getAppUser() != null && email.equals(ud.getAppUser().getEmail())) {
                return ud.getAppUser();
            }
        } catch (Exception ignored) {}
        return null;
    }

    // ── IP / UA extraction ────────────────────────────────────────────────────

    private static String extractIp() {
        try {
            var attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs == null) return null;
            HttpServletRequest req = attrs.getRequest();
            return com.braify.shared.ClientIp.of(req);
        } catch (Exception e) { return null; }
    }

    private static String extractUa() {
        try {
            var attrs = (ServletRequestAttributes) RequestContextHolder.getRequestAttributes();
            if (attrs == null) return null;
            return attrs.getRequest().getHeader("User-Agent");
        } catch (Exception e) { return null; }
    }

    // ── Write (public API — backward-compatible overloads) ────────────────────

    /**
     * Full entry with organisation scope.
     * All other overloads delegate here; maintains the 8-param signature used
     * by existing callers (TemplateService, ESignService, etc.).
     */
    public AuditLog log(String resourceId,
                        String resourceName,
                        AuditLog.Action action,
                        AuditLog.ResourceType resourceType,
                        int version,
                        Map<String, Object> changes,
                        String performedBy,
                        String organizationId) {
        return persist(resourceId, resourceName, action, resourceType, version,
                changes, performedBy, organizationId, AuditLog.Outcome.SUCCESS, null);
    }

    /** 7-param overload — organizationId defaults to null. */
    public AuditLog log(String resourceId,
                        String resourceName,
                        AuditLog.Action action,
                        AuditLog.ResourceType resourceType,
                        int version,
                        Map<String, Object> changes,
                        String performedBy) {
        return log(resourceId, resourceName, action, resourceType, version, changes, performedBy, null);
    }

    /** 6-param overload — performer defaults to "system", orgId to null. */
    public AuditLog log(String resourceId,
                        String resourceName,
                        AuditLog.Action action,
                        AuditLog.ResourceType resourceType,
                        int version,
                        Map<String, Object> changes) {
        return log(resourceId, resourceName, action, resourceType, version, changes, "system", null);
    }

    /**
     * Preferred overload — accepts the {@link AppUser} directly so that
     * {@code performedByUserId}, {@code performedByRole} and display name are
     * captured without an extra database round-trip.
     *
     * <p>Use this in new code; the email-based overloads are kept for backward
     * compatibility with existing call sites.
     */
    public AuditLog logByUser(String resourceId,
                              String resourceName,
                              AuditLog.Action action,
                              AuditLog.ResourceType resourceType,
                              int version,
                              Map<String, Object> changes,
                              AppUser performer) {
        return persistByUser(resourceId, resourceName, action, resourceType, version,
                changes, performer, AuditLog.Outcome.SUCCESS, null);
    }

    /**
     * Records a failed action for compliance trail.
     * Outcome is set to FAILURE and the failure reason is stored.
     */
    public AuditLog logFailure(String resourceId,
                               String resourceName,
                               AuditLog.Action action,
                               AuditLog.ResourceType resourceType,
                               String performedBy,
                               String organizationId,
                               String failureReason) {
        return persist(resourceId, resourceName, action, resourceType, 0, null,
                performedBy, organizationId, AuditLog.Outcome.FAILURE, failureReason);
    }

    /**
     * Records a failed action by a known AppUser.
     */
    public AuditLog logFailureByUser(String resourceId,
                                     String resourceName,
                                     AuditLog.Action action,
                                     AuditLog.ResourceType resourceType,
                                     AppUser performer,
                                     String failureReason) {
        return persistByUser(resourceId, resourceName, action, resourceType, 0,
                null, performer, AuditLog.Outcome.FAILURE, failureReason);
    }

    // ── Core write ────────────────────────────────────────────────────────────

    /**
     * Core write path — performer identified by email (backward-compat).
     * Looks up the user record from the email to obtain userId, role, and name.
     */
    private AuditLog persist(String resourceId,
                             String resourceName,
                             AuditLog.Action action,
                             AuditLog.ResourceType resourceType,
                             int version,
                             Map<String, Object> changes,
                             String performedBy,
                             String organizationId,
                             AuditLog.Outcome outcome,
                             String failureReason) {

        // Snapshot performer display info (non-blocking; failures silently skipped)
        String performedByUserId = null;
        String performedByName   = null;
        String performedByRole   = null;
        String performer         = (performedBy != null) ? performedBy : "system";
        if (!"system".equals(performer)) {
            try {
                // The caller is almost always the authenticated user — take id/role/name from the
                // SecurityContext principal instead of a findByEmail round-trip per audited write.
                AppUser principalUser = currentPrincipalUser(performer);
                var opt = principalUser != null ? Optional.of(principalUser) : userRepository.findByEmail(performer);
                if (opt.isPresent()) {
                    var u = opt.get();
                    performedByUserId = u.getId();
                    performedByRole   = u.getRole() != null ? u.getRole().name() : null;
                    String full = (u.getFirstName() + " " + u.getLastName()).trim();
                    if (!full.isBlank()) performedByName = full;
                }
            } catch (Exception ignored) {}
        }

        // Set timestamp manually so computeHash() has a stable value before save
        LocalDateTime now = LocalDateTime.now();

        AuditLog entry = AuditLog.builder()
                .templateId(resourceId)
                .templateName(resourceName)
                .action(action)
                .resourceType(resourceType)
                .versionNumber(version)
                .performedBy(performer)
                .performedByUserId(performedByUserId)
                .performedByName(performedByName)
                .performedByRole(performedByRole)
                .changes(changes)
                .organizationId(organizationId)
                .timestamp(now)
                .ipAddress(extractIp())
                .userAgent(extractUa())
                .severity(resolveSeverity(action))
                .outcome(outcome)
                .failureReason(failureReason)
                .sessionId(extractSessionId())
                .build();

        AuditLog saved = finalizeAndSave(entry);
        log.debug("Audit logged: action={} resource={} resourceId='{}' by='{}' role='{}'",
                action, resourceType, resourceId, performer, performedByRole);
        return saved;
    }

    /**
     * Preferred core write path — performer supplied as an {@link AppUser} object.
     * No extra DB lookup needed; userId, role, and name are taken directly from the user.
     */
    private AuditLog persistByUser(String resourceId,
                                   String resourceName,
                                   AuditLog.Action action,
                                   AuditLog.ResourceType resourceType,
                                   int version,
                                   Map<String, Object> changes,
                                   AppUser performer,
                                   AuditLog.Outcome outcome,
                                   String failureReason) {

        String displayName = (performer.getFirstName() + " " + performer.getLastName()).trim();

        LocalDateTime now = LocalDateTime.now();

        AuditLog entry = AuditLog.builder()
                .templateId(resourceId)
                .templateName(resourceName)
                .action(action)
                .resourceType(resourceType)
                .versionNumber(version)
                .performedByUserId(performer.getId())
                .performedBy(performer.getEmail())
                .performedByName(displayName.isBlank() ? null : displayName)
                .performedByRole(performer.getRole() != null ? performer.getRole().name() : null)
                .changes(changes)
                .organizationId(performer.getOrganizationId())
                .timestamp(now)
                .ipAddress(extractIp())
                .userAgent(extractUa())
                .severity(resolveSeverity(action))
                .outcome(outcome)
                .failureReason(failureReason)
                .sessionId(extractSessionId())
                .build();

        AuditLog saved = finalizeAndSave(entry);
        log.debug("Audit logged: action={} resource={} resourceId='{}' userId='{}' role='{}'",
                action, resourceType, resourceId, performer.getId(),
                performer.getRole() != null ? performer.getRole().name() : "null");
        return saved;
    }

    // ── Read — single resource ────────────────────────────────────────────────

    /** All logs for a specific resource (PDF template, email template, user…), newest first. */
    public List<AuditLog> getForOwnAccount(AppUser caller) {
        return auditLogRepository.findByTemplateIdOrderByTimestampDesc(caller.getId());
    }

    /** All logs for a specific resource the caller is allowed to see, newest first. */
    public List<AuditLog> getForResource(String resourceId, AppUser caller) {
        // Same visibility rules as the main list — a resource id alone must never open another
        // organisation's (or a higher role's) entries.
        List<Criteria> parts = new ArrayList<>();
        addRoleScope(caller, null, parts);
        parts.add(Criteria.where("templateId").is(resourceId));
        Query query = Query.query(toCriteria(parts))
                .with(Sort.by(Sort.Direction.DESC, "timestamp"))
                .limit(RESOURCE_LOG_LIMIT);
        return mongoTemplate.find(query, AuditLog.class);
    }

    /** Most recent entries returned for one resource. */
    private static final int RESOURCE_LOG_LIMIT = 500;

    // ── Integrity verification ─────────────────────────────────────────────────

    /**
     * Re-walks the v2 hash chain in insertion order, recomputing each entry's hash and
     * checking each link against the previous entry's hash. Any mismatch means a record
     * was edited (hash mismatch) or deleted/inserted/reordered (chain-link mismatch).
     *
     * @param max safety cap on number of v2 entries to scan
     * @return report: {checked, valid, broken, firstBrokenId, intact, legacyUnverified, truncated}
     */
    public Map<String, Object> verifyIntegrity(int max) {
        int cap = Math.max(1, Math.min(max, 200_000));
        List<AuditLog> entries = auditLogRepository
                .findByHashVersionGreaterThanEqualOrderByTimestampAscIdAsc(HASH_VERSION, PageRequest.of(0, cap));

        long checked = 0, valid = 0, broken = 0;
        String firstBrokenId = null;
        String expectedPrev  = null; // set after the first entry

        for (int i = 0; i < entries.size(); i++) {
            AuditLog e = entries.get(i);
            checked++;
            boolean ok = true;
            // chain link — the first scanned entry anchors the chain
            if (i > 0 && !nullSafe(expectedPrev).equals(nullSafe(e.getPreviousHash()))) ok = false;
            // full-record hash
            String recomputed = computeHash(e);
            if (recomputed == null || !recomputed.equals(e.getIntegrityHash())) ok = false;

            if (ok) valid++;
            else { broken++; if (firstBrokenId == null) firstBrokenId = e.getId(); }
            expectedPrev = e.getIntegrityHash();
        }

        Map<String, Object> r = new LinkedHashMap<>();
        r.put("checked", checked);
        r.put("valid", valid);
        r.put("broken", broken);
        r.put("firstBrokenId", firstBrokenId);
        r.put("intact", broken == 0);
        r.put("legacyUnverified", auditLogRepository.countByHashVersionLessThan(HASH_VERSION));
        r.put("truncated", entries.size() >= cap);
        return r;
    }

    // ── Read — paginated, role-scoped, multi-filter ───────────────────────────

    /**
     * Paginated audit log scoped by the caller's role with optional multi-dimensional
     * filtering.  Uses MongoTemplate so every combination of filters can be expressed
     * as a single Criteria without combinatorial repository methods.
     *
     * <ul>
     *   <li>PLATFORM_ADMIN → all entries; pass {@code orgId} to scope to one org</li>
     *   <li>ORG_ADMIN      → entries performed by any user in their org</li>
     *   <li>ADMIN          → entries by ADMIN + USER in their org</li>
     *   <li>USER           → own entries only</li>
     * </ul>
     */
    public Page<AuditLog> getAll(int page, int size,
                                 AuditLog.ResourceType resourceType,
                                 String orgId,
                                 AuditLog.Action action,
                                 String performedBy,
                                 LocalDateTime from,
                                 LocalDateTime to,
                                 AppUser caller) {

        List<Criteria> parts = new ArrayList<>();
        addRoleScope(caller, orgId, parts);

        if (resourceType != null)
            parts.add(Criteria.where("resourceType").is(resourceType));
        if (action != null)
            parts.add(Criteria.where("action").is(action));
        if (performedBy != null && !performedBy.isBlank())
            parts.add(Criteria.where("performedBy").regex(performedBy, "i"));
        if (from != null && to != null)
            parts.add(Criteria.where("timestamp").gte(from).lte(to));
        else if (from != null)
            parts.add(Criteria.where("timestamp").gte(from));
        else if (to != null)
            parts.add(Criteria.where("timestamp").lte(to));

        Criteria combined = toCriteria(parts);
        Query    query    = Query.query(combined).with(Sort.by(Sort.Direction.DESC, "timestamp"));

        long          total   = mongoTemplate.count(query, AuditLog.class);
        List<AuditLog> items  = mongoTemplate.find(
                query.skip((long) page * size).limit(size), AuditLog.class);

        return new PageImpl<>(items, PageRequest.of(page, size), total);
    }

    // ── Stats ─────────────────────────────────────────────────────────────────

    /**
     * Returns four aggregate counts scoped by the caller's role:
     * total, today, critical, failures.
     */
    public Map<String, Long> getStats(AppUser caller, String orgId) {
        List<Criteria> base = new ArrayList<>();
        addRoleScope(caller, orgId, base);
        Criteria scope = toCriteria(base);

        LocalDateTime dayStart = LocalDate.now().atStartOfDay();

        long total    = mongoTemplate.count(Query.query(scope), AuditLog.class);
        long today    = mongoTemplate.count(Query.query(and(scope, Criteria.where("timestamp").gte(dayStart))), AuditLog.class);
        long critical = mongoTemplate.count(Query.query(and(scope, Criteria.where("severity").is(AuditLog.Severity.CRITICAL))), AuditLog.class);
        long failures = mongoTemplate.count(Query.query(and(scope, Criteria.where("outcome").is(AuditLog.Outcome.FAILURE))), AuditLog.class);

        Map<String, Long> stats = new LinkedHashMap<>();
        stats.put("total",    total);
        stats.put("today",    today);
        stats.put("critical", critical);
        stats.put("failures", failures);
        return stats;
    }

    // ── CSV export ────────────────────────────────────────────────────────────

    /**
     * Exports up to 10 000 log entries (same filters as getAll) as UTF-8 CSV bytes.
     * The caller's role scope is always applied — admin can't bypass their constraints.
     */
    public byte[] exportCsv(AuditLog.ResourceType resourceType,
                             String orgId,
                             AuditLog.Action action,
                             String performedBy,
                             LocalDateTime from,
                             LocalDateTime to,
                             AppUser caller) {

        List<Criteria> parts = new ArrayList<>();
        addRoleScope(caller, orgId, parts);
        if (resourceType != null) parts.add(Criteria.where("resourceType").is(resourceType));
        if (action       != null) parts.add(Criteria.where("action").is(action));
        if (performedBy  != null && !performedBy.isBlank()) parts.add(Criteria.where("performedBy").regex(performedBy, "i"));
        if (from != null && to != null) parts.add(Criteria.where("timestamp").gte(from).lte(to));
        else if (from != null)          parts.add(Criteria.where("timestamp").gte(from));
        else if (to   != null)          parts.add(Criteria.where("timestamp").lte(to));

        List<AuditLog> logs = mongoTemplate.find(
                Query.query(toCriteria(parts))
                     .with(Sort.by(Sort.Direction.DESC, "timestamp"))
                     .limit(10_000),
                AuditLog.class);

        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
        StringBuilder csv = new StringBuilder();
        csv.append("Timestamp,Action,Severity,Outcome,ResourceType,ResourceName,ResourceId,")
           .append("OrganizationId,PerformedByUserId,PerformedBy,PerformedByName,PerformedByRole,")
           .append("IpAddress,UserAgent,Reason,FailureReason,IntegrityHash\n");

        for (AuditLog l : logs) {
            csv.append(csv(l.getTimestamp()     != null ? l.getTimestamp().format(fmt) : "")).append(',');
            csv.append(csv(l.getAction()        != null ? l.getAction().name()         : "")).append(',');
            csv.append(csv(l.getSeverity()      != null ? l.getSeverity().name()       : "")).append(',');
            csv.append(csv(l.getOutcome()       != null ? l.getOutcome().name()        : "")).append(',');
            csv.append(csv(l.getResourceType()  != null ? l.getResourceType().name()   : "")).append(',');
            csv.append(csv(l.getTemplateName())).append(',');
            csv.append(csv(l.getTemplateId())).append(',');
            csv.append(csv(l.getOrganizationId())).append(',');
            csv.append(csv(l.getPerformedByUserId())).append(',');
            csv.append(csv(l.getPerformedBy())).append(',');
            csv.append(csv(l.getPerformedByName())).append(',');
            csv.append(csv(l.getPerformedByRole())).append(',');
            csv.append(csv(l.getIpAddress())).append(',');
            csv.append(csv(l.getUserAgent())).append(',');
            csv.append(csv(l.getReason())).append(',');
            csv.append(csv(l.getFailureReason())).append(',');
            csv.append(csv(l.getIntegrityHash())).append('\n');
        }
        return csv.toString().getBytes(StandardCharsets.UTF_8);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Adds role-based scoping criteria to the provided list.
     *
     * <p>Visibility rules (per compliance spec):
     * <ul>
     *   <li>PLATFORM_ADMIN — all entries; optionally scoped to one org via {@code orgId}</li>
     *   <li>ORG_ADMIN      — all entries within their org
     *                        (performedByRole ∈ {ORG_ADMIN, ADMIN, USER})</li>
     *   <li>ADMIN          — ADMIN + USER entries within their org
     *                        (ORG_ADMIN actions are hidden from ADMIN)</li>
     *   <li>USER           — only their own entries (matched by performedByUserId)</li>
     * </ul>
     *
     * <p>Filtering uses the stored {@code performedByRole} field rather than looking up
     * current user emails, so historical entries are evaluated against the role that was
     * held <em>at the time of the action</em>.  This prevents role changes from
     * retroactively altering what is visible.  Entries written before {@code performedByRole}
     * was introduced fall back to the {@code performedBy} (email) field.
     */
    private void addRoleScope(AppUser caller, String orgId, List<Criteria> parts) {
        switch (caller.getRole()) {
            case PLATFORM_ADMIN -> {
                // Sees everything; optionally scoped to one org
                if (orgId != null && !orgId.isBlank())
                    parts.add(Criteria.where("organizationId").is(orgId));
            }
            case ORG_ADMIN -> {
                // All entries within own org — ORG_ADMIN, ADMIN, and USER actions all visible
                parts.add(Criteria.where("organizationId").is(caller.getOrganizationId()));
                // ORG_ADMIN does NOT see PLATFORM_ADMIN actions (those have no orgId)
            }
            case ADMIN -> {
                // Only ADMIN + USER role actions within own org; ORG_ADMIN actions hidden
                parts.add(Criteria.where("organizationId").is(caller.getOrganizationId()));
                // Filter by performedByRole — hide ORG_ADMIN entries
                // Legacy entries without performedByRole fall back to userId match
                Criteria byRole = Criteria.where("performedByRole")
                        .in(List.of("ADMIN", "USER"));
                Criteria legacyOwn = new Criteria().andOperator(
                        Criteria.where("performedByRole").exists(false),
                        Criteria.where("performedByUserId").is(caller.getId())
                );
                parts.add(new Criteria().orOperator(byRole, legacyOwn));
            }
            default -> {
                // USER — own entries only, matched by stable userId
                if (caller.getId() != null) {
                    parts.add(Criteria.where("performedByUserId").is(caller.getId()));
                } else {
                    // Fallback for legacy entries without userId stored
                    parts.add(Criteria.where("performedBy").is(caller.getEmail()));
                }
            }
        }
    }

    /** Merges a list of criteria into a single Criteria (and-combination). */
    private static Criteria toCriteria(List<Criteria> parts) {
        if (parts.isEmpty())     return new Criteria();
        if (parts.size() == 1)  return parts.get(0);
        return new Criteria().andOperator(parts.toArray(Criteria[]::new));
    }

    /** Combines an existing criteria with one more condition via $and. */
    private static Criteria and(Criteria base, Criteria extra) {
        return new Criteria().andOperator(base, extra);
    }

    /** RFC-4180-compliant CSV field quoting. */
    private static String csv(String value) {
        if (value == null) return "";
        if (value.contains(",") || value.contains("\"") || value.contains("\n"))
            return "\"" + value.replace("\"", "\"\"") + "\"";
        return value;
    }
}
