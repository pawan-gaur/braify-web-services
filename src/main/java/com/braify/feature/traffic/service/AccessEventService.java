package com.braify.feature.traffic.service;

import com.braify.feature.esign.model.ESignAuditEvent;
import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.session.model.UserSession;
import com.braify.feature.traffic.model.AccessEvent;
import com.braify.shared.AsyncRunner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * Records {@link AccessEvent}s: website page views (public beacon), sign-ins, e-sign signer
 * actions and external API calls. Geo + device are resolved here; the insert runs off the request
 * thread and never throws — analytics must not break sign-in, signing or the API.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccessEventService {

    /** E-sign events worth showing on the map (signer actions, not internal steps). */
    static final Set<ESignAuditEvent.EventType> ESIGN_EVENTS = Set.of(
            ESignAuditEvent.EventType.LINK_OPENED, ESignAuditEvent.EventType.DOCUMENT_VIEWED,
            ESignAuditEvent.EventType.DOCUMENT_SUBMITTED);

    private static final Pattern VISITOR_ID = Pattern.compile("[A-Za-z0-9-]{8,64}");
    /** Website beacons per IP per minute (abuse guard for the public endpoint). */
    static final int MAX_VISITS_PER_IP_PER_MINUTE = 60;
    /** Ceiling on website page views recorded per minute, whatever address they claim to come from. */
    static final int MAX_VISITS_PER_MINUTE = 3000;
    static final int MAX_TRACKED_IPS = 20_000;

    private final MongoTemplate mongo;
    private final GeoIpService  geo;
    private final AsyncRunner   async;

    @Value("${app.access-analytics.enabled:true}")
    private boolean enabled = true;

    @Value("${app.access-analytics.api-calls:true}")
    private boolean recordApiCalls = true;

    @Value("${app.frontend-url:}")
    private String frontendUrl;

    private final Map<String, AtomicInteger> visitsPerIp = new ConcurrentHashMap<>();
    private volatile long visitWindow = 0;
    private final AtomicInteger visitsThisMinute = new AtomicInteger();

    public record Visit(String path, String referrer, String visitorId, String utmSource, String utmMedium, String utmCampaign) {}

    // ── Recording ────────────────────────────────────────────────────────────

    /** Public website page view. Returns false when ignored (bot, rate-limited, invalid). */
    public boolean website(Visit v, String ip, String userAgent) {
        if (!enabled || v == null || UserAgents.isBot(userAgent) || !allowVisit(ip)) return false;
        String path = clean(v.path() == null ? null : v.path().split("[?#]", 2)[0], 200);   // never keep query strings (tokens)
        if (path == null || !path.startsWith("/")) return false;
        record(AccessEvent.builder()
                .type(AccessEvent.Type.WEBSITE).action("VIEW")
                .path(path)
                .referrer(referrerHost(v.referrer()))
                .visitorId(v.visitorId() != null && VISITOR_ID.matcher(v.visitorId()).matches() ? v.visitorId() : null)
                .utmSource(clean(v.utmSource(), 100)).utmMedium(clean(v.utmMedium(), 100)).utmCampaign(clean(v.utmCampaign(), 100))
                .ip(ip).userAgent(userAgent)
                .build());
        return true;
    }

    /** A sign-in (session issued) — Braify users and signer-portal accounts. */
    public void signIn(String userId, String email, String orgId, String role, String method, String ip, String userAgent) {
        if (!enabled) return;
        record(AccessEvent.builder().type(AccessEvent.Type.SIGN_IN).action(method)
                .userId(userId).email(email).orgId(orgId).role(role).ip(ip).userAgent(userAgent).build());
    }

    /** A signer action on an e-sign document (only {@link #ESIGN_EVENTS} by signers are kept). */
    public void esign(String documentId, ESignAuditEvent.ActorType actorType, ESignAuditEvent.EventType event,
                      String actor, String ip, String userAgent) {
        if (!enabled || actorType != ESignAuditEvent.ActorType.CLIENT || !ESIGN_EVENTS.contains(event)) return;
        record(AccessEvent.builder().type(AccessEvent.Type.ESIGN).action(event.name())
                .documentId(documentId).email(actor != null && actor.contains("@") ? actor : null)
                .ip(ip).userAgent(userAgent).build());
    }

    /** An external API call authenticated with an organisation API key. */
    public void apiCall(String orgId, String keyPrefix, String method, String path, String ip, String userAgent) {
        if (!enabled || !recordApiCalls) return;
        record(AccessEvent.builder().type(AccessEvent.Type.API).action(method + " " + clean(path, 150))
                .orgId(orgId).apiKeyPrefix(keyPrefix).ip(ip).userAgent(userAgent).build());
    }

    /** Fills time, location and device, then inserts off the request thread. */
    void record(AccessEvent e) {
        try {
            if (e.getAt() == null) e.setAt(LocalDateTime.now());
            async.run(() -> insert(enrich(e)));
        } catch (Exception ex) {
            log.debug("Access event dropped: {}", ex.getMessage());
        }
    }

    AccessEvent enrich(AccessEvent e) {
        GeoIpService.Geo g = geo.lookup(e.getIp());
        if (g != null) {
            e.setCountryCode(g.countryCode());
            e.setCountry(g.country());
            e.setRegion(g.region());
            e.setCity(g.city());
            e.setLatitude(g.latitude());
            e.setLongitude(g.longitude());
        }
        UserAgents.Info ua = UserAgents.parse(e.getUserAgent());
        e.setDeviceType(ua.deviceType());
        e.setBrowser(ua.browser());
        e.setOs(ua.os());
        if (e.getUserAgent() != null && e.getUserAgent().length() > 300) e.setUserAgent(e.getUserAgent().substring(0, 300));
        if (e.getType() == AccessEvent.Type.ESIGN && e.getOrgId() == null && e.getDocumentId() != null) {
            try {
                Document d = mongo.getCollection(mongo.getCollectionName(ESignDocument.class))
                        .find(new Document("_id", toObjectIdOrString(e.getDocumentId()))).projection(new Document("orgId", 1)).first();
                if (d != null) e.setOrgId(d.getString("orgId"));
            } catch (Exception ex) {
                log.debug("Couldn't resolve the org of e-sign document {}: {}", e.getDocumentId(), ex.getMessage());
            }
        }
        return e;
    }

    private void insert(AccessEvent e) {
        try {
            mongo.insert(e);
        } catch (DuplicateKeyException dup) {
            // imported already (sourceId)
        } catch (Exception ex) {
            log.warn("Couldn't store access event ({}): {}", e.getType(), ex.getMessage());
        }
    }

    // ── History import ───────────────────────────────────────────────────────

    private final java.util.concurrent.atomic.AtomicBoolean importing = new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Imports past sign-ins ({@code user_sessions}) and signer actions ({@code esign_audit_events})
     * that have an IP. Idempotent ({@code sourceId}); runs in the background.
     * @return false when an import is already running
     */
    public boolean importHistory() {
        if (!importing.compareAndSet(false, true)) return false;
        async.run(() -> {
            int sessions = 0, esign = 0;
            try {
                for (UserSession s : mongo.find(Query.query(Criteria.where("ipAddress").ne(null)), UserSession.class)) {
                    AccessEvent e = AccessEvent.builder().type(AccessEvent.Type.SIGN_IN)
                            .action(s.getPrincipalType() != null && s.getPrincipalType().equalsIgnoreCase("SIGNER") ? "SIGNER" : "IMPORTED")
                            .at(s.getCreatedAt() != null ? s.getCreatedAt() : LocalDateTime.now())
                            .userId(s.getUserId()).email(s.getPrincipalEmail()).orgId(s.getOrganizationId()).role(s.getUserRole())
                            .ip(s.getIpAddress()).userAgent(s.getDeviceInfo()).sourceId("session:" + s.getId()).build();
                    insert(enrich(e));
                    sessions++;
                }
                for (ESignAuditEvent a : mongo.find(Query.query(Criteria.where("ipAddress").ne(null)
                        .and("actorType").is(ESignAuditEvent.ActorType.CLIENT).and("event").in(ESIGN_EVENTS)), ESignAuditEvent.class)) {
                    AccessEvent e = AccessEvent.builder().type(AccessEvent.Type.ESIGN).action(a.getEvent().name())
                            .at(a.getTimestamp() != null ? a.getTimestamp() : LocalDateTime.now())
                            .documentId(a.getDocumentId()).email(a.getActor() != null && a.getActor().contains("@") ? a.getActor() : null)
                            .ip(a.getIpAddress()).userAgent(a.getUserAgent()).sourceId("esign:" + a.getId()).build();
                    insert(enrich(e));
                    esign++;
                }
                log.info("Access history import: {} sign-ins, {} e-sign events processed", sessions, esign);
            } finally {
                importing.set(false);
            }
        });
        return true;
    }

    public boolean importRunning() {
        return importing.get();
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Simple fixed one-minute window per IP. */
    boolean allowVisit(String ip) {
        long minute = System.currentTimeMillis() / 60_000;
        if (minute != visitWindow) { visitsPerIp.clear(); visitsThisMinute.set(0); visitWindow = minute; }
        // Two ceilings that don't depend on the caller's address: total page views recorded per
        // minute, and how many distinct addresses are tracked (bounds this map's memory).
        if (visitsThisMinute.incrementAndGet() > MAX_VISITS_PER_MINUTE) return false;
        if (visitsPerIp.size() >= MAX_TRACKED_IPS && !visitsPerIp.containsKey(ip == null ? "?" : ip)) return false;
        return visitsPerIp.computeIfAbsent(ip == null ? "?" : ip, k -> new AtomicInteger()).incrementAndGet() <= MAX_VISITS_PER_IP_PER_MINUTE;
    }

    /** Host of an external referrer; null for empty, invalid or our own site. */
    String referrerHost(String referrer) {
        if (referrer == null || referrer.isBlank()) return null;
        try {
            String host = URI.create(referrer.trim()).getHost();
            if (host == null) return null;
            host = host.toLowerCase().replaceFirst("^www\\.", "");
            String own = frontendUrl == null || frontendUrl.isBlank() ? null : URI.create(frontendUrl).getHost();
            if (own != null && host.equals(own.toLowerCase().replaceFirst("^www\\.", ""))) return null;
            return host.length() > 100 ? host.substring(0, 100) : host;
        } catch (Exception e) {
            return null;
        }
    }

    static String clean(String s, int max) {
        if (s == null) return null;
        String t = s.trim().replaceAll("[\\p{Cntrl}]", "");
        if (t.isEmpty()) return null;
        return t.length() > max ? t.substring(0, max) : t;
    }

    private static Object toObjectIdOrString(String id) {
        return org.bson.types.ObjectId.isValid(id) ? new org.bson.types.ObjectId(id) : id;
    }
}
