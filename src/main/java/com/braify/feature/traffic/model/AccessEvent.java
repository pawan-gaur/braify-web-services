package com.braify.feature.traffic.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.CompoundIndexes;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/**
 * One access to Braify, for the Platform Admin traffic &amp; locations report: a public website
 * page view, a sign-in, an e-sign signer action or an external API call. Location is looked up
 * from the IP when the event is recorded (local DB-IP Lite database), so reports never call out.
 * The full IP is kept (Platform Admin decision, 2026-12-01).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "access_events")
@CompoundIndexes({
        @CompoundIndex(name = "type_at", def = "{'type': 1, 'at': -1}"),
        @CompoundIndex(name = "country_at", def = "{'countryCode': 1, 'at': -1}"),
        @CompoundIndex(name = "org_at", def = "{'orgId': 1, 'at': -1}")
})
public class AccessEvent {

    public enum Type { WEBSITE, SIGN_IN, ESIGN, API }

    @Id
    private String id;

    private Type type;
    /** What happened: "VIEW" (website), sign-in method (PASSWORD, OTP, MFA, SIGNUP, SIGNER…),
     *  e-sign event (LINK_OPENED, DOCUMENT_VIEWED, DOCUMENT_SUBMITTED…), or "GET /api/external/…". */
    private String action;

    @Indexed
    private LocalDateTime at;

    // ── Where ──
    private String ip;
    /** ISO 3166-1 alpha-2; "--" for private / local addresses, null when unknown. */
    private String countryCode;
    private String country;
    private String region;
    private String city;
    private Double latitude;
    private Double longitude;

    // ── Device ──
    /** DESKTOP, MOBILE, TABLET, BOT, SERVER (API clients), UNKNOWN. */
    private String deviceType;
    private String browser;
    private String os;
    private String userAgent;

    // ── Who / what ──
    private String orgId;
    private String userId;
    private String email;
    private String role;
    private String apiKeyPrefix;
    private String documentId;

    // ── Website ──
    /** Random id kept in the visitor's browser (localStorage) — counts unique visitors without cookies. */
    private String visitorId;
    private String path;
    /** Referring site (host only), null for direct / same-site. */
    private String referrer;
    private String utmSource;
    private String utmMedium;
    private String utmCampaign;

    /** Imported history: "session:&lt;id&gt;" / "esign:&lt;id&gt;" (unique, so an import can be re-run). */
    @Indexed(unique = true, sparse = true)
    private String sourceId;
}
