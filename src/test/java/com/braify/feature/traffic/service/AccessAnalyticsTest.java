package com.braify.feature.traffic.service;

import com.braify.feature.esign.model.ESignAuditEvent;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.traffic.model.AccessEvent;
import com.braify.shared.AsyncRunner;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.File;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class AccessAnalyticsTest {

    MongoTemplate mongo = mock(MongoTemplate.class);
    GeoIpService geo = mock(GeoIpService.class);
    AsyncRunner async = mock(AsyncRunner.class);
    AccessEventService svc = new AccessEventService(mongo, geo, async);

    {
        doAnswer(i -> { ((Runnable) i.getArgument(0)).run(); return null; }).when(async).run(any());
        ReflectionTestUtils.setField(svc, "frontendUrl", "https://www.braify.com");
        when(geo.lookup("41.90.1.2")).thenReturn(new GeoIpService.Geo("KE", "Kenya", "Nairobi County", "Nairobi", -1.28, 36.82));
    }

    private AccessEvent stored() {
        ArgumentCaptor<AccessEvent> c = ArgumentCaptor.forClass(AccessEvent.class);
        verify(mongo).insert(c.capture());
        return c.getValue();
    }

    private static final String CHROME_MAC = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36";

    @Test void websiteVisitGetsLocationDeviceAndCleanFields() {
        boolean ok = svc.website(new AccessEventService.Visit("/pricing?token=secret#faq", "https://www.google.com/search?q=braify",
                "abc12345-visitor", "linkedin", "social", "launch"), "41.90.1.2", CHROME_MAC);
        assertThat(ok).isTrue();
        AccessEvent e = stored();
        assertThat(e.getType()).isEqualTo(AccessEvent.Type.WEBSITE);
        assertThat(e.getPath()).isEqualTo("/pricing");                 // query string never stored
        assertThat(e.getReferrer()).isEqualTo("google.com");
        assertThat(e.getCountryCode()).isEqualTo("KE");
        assertThat(e.getCity()).isEqualTo("Nairobi");
        assertThat(e.getDeviceType()).isEqualTo("DESKTOP");
        assertThat(e.getBrowser()).isEqualTo("Chrome");
        assertThat(e.getOs()).isEqualTo("macOS");
        assertThat(e.getUtmSource()).isEqualTo("linkedin");
        assertThat(e.getIp()).isEqualTo("41.90.1.2");
    }

    @Test void botsInvalidPathsAndOwnReferrerAreHandled() {
        assertThat(svc.website(new AccessEventService.Visit("/", null, null, null, null, null), "1.2.3.4",
                "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)")).isFalse();
        assertThat(svc.website(new AccessEventService.Visit("javascript:alert(1)", null, null, null, null, null), "1.2.3.4", CHROME_MAC)).isFalse();
        assertThat(svc.referrerHost("https://braify.com/features")).isNull();
        assertThat(svc.referrerHost("not a url")).isNull();
        verify(mongo, never()).insert(any(AccessEvent.class));
    }

    @Test void websiteBeaconIsRateLimitedPerIp() {
        for (int i = 0; i < AccessEventService.MAX_VISITS_PER_IP_PER_MINUTE; i++) assertThat(svc.allowVisit("9.9.9.9")).isTrue();
        assertThat(svc.allowVisit("9.9.9.9")).isFalse();
        assertThat(svc.allowVisit("8.8.8.8")).isTrue();
    }

    @Test void onlySignerEsignActionsAreRecorded() {
        svc.esign("d1", ESignAuditEvent.ActorType.CREATOR, ESignAuditEvent.EventType.DOCUMENT_SENT, "u1", "41.90.1.2", CHROME_MAC);
        svc.esign("d1", ESignAuditEvent.ActorType.CLIENT, ESignAuditEvent.EventType.FIELD_SIGNED, "a@b.c", "41.90.1.2", CHROME_MAC);
        verify(mongo, never()).insert(any(AccessEvent.class));
        when(mongo.getCollectionName(any())).thenReturn("esign_documents");
        when(mongo.getCollection("esign_documents")).thenThrow(new RuntimeException("no db in unit test"));
        svc.esign("d1", ESignAuditEvent.ActorType.CLIENT, ESignAuditEvent.EventType.DOCUMENT_SUBMITTED, "signer@example.com", "41.90.1.2", CHROME_MAC);
        // the org lookup failing must not throw out of the e-sign flow
    }

    @Test void signInAndApiCallsAreStored() {
        svc.signIn("u1", "a@example.com", "org1", "ORG_ADMIN", "PASSWORD+MFA", "41.90.1.2", CHROME_MAC);
        AccessEvent e = stored();
        assertThat(e.getType()).isEqualTo(AccessEvent.Type.SIGN_IN);
        assertThat(e.getAction()).isEqualTo("PASSWORD+MFA");
        assertThat(e.getCountry()).isEqualTo("Kenya");
        reset(mongo);
        svc.apiCall("org1", "brfy_ab12", "POST", "/api/external/pdf/generate", "41.90.1.2", "python-requests/2.31");
        AccessEvent api = stored();
        assertThat(api.getDeviceType()).isEqualTo("SERVER");
        assertThat(api.getBrowser()).isEqualTo("python-requests/2.31");
        assertThat(api.getAction()).isEqualTo("POST /api/external/pdf/generate");
    }

    @Test void userAgents() {
        assertThat(UserAgents.parse("Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"))
                .isEqualTo(new UserAgents.Info("MOBILE", "Safari", "iOS"));
        assertThat(UserAgents.parse("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0 Safari/537.36 Edg/131.0"))
                .isEqualTo(new UserAgents.Info("DESKTOP", "Edge", "Windows"));
        assertThat(UserAgents.parse(null).deviceType()).isEqualTo("UNKNOWN");
        assertThat(UserAgents.isBot("Mozilla/5.0 (compatible; bingbot/2.0)")).isTrue();
    }

    @Test void geoRecordMapping() {
        Map<String, Object> rec = Map.of(
                "country", Map.of("iso_code", "RW", "names", Map.of("en", "Rwanda")),
                "subdivisions", List.of(Map.of("names", Map.of("en", "Kigali City"))),
                "city", Map.of("names", Map.of("en", "Kigali")),
                "location", Map.of("latitude", -1.95, "longitude", 30.06));
        assertThat(GeoIpService.toGeo(rec)).isEqualTo(new GeoIpService.Geo("RW", "Rwanda", "Kigali City", "Kigali", -1.95, 30.06));
    }

    /** Uses the real DB-IP database when it has been downloaded locally (geoip/, git-ignored). */
    @Test void realDatabaseLookupWhenAvailable() {
        File db = new File("geoip/dbip-city-lite.mmdb");
        Assumptions.assumeTrue(db.isFile(), "no local GeoIP database");
        GeoIpService real = new GeoIpService(mock(ErrorReporter.class));
        assertThat(real.open(db)).isTrue();
        GeoIpService.Geo g = real.lookup("8.8.8.8");
        assertThat(g).isNotNull();
        assertThat(g.countryCode()).isEqualTo("US");
        assertThat(real.lookup("192.168.1.10")).isEqualTo(GeoIpService.Geo.LOCAL);
        assertThat(real.lookup("not-an-ip")).isNull();
        assertThat(real.status().loaded()).isTrue();
    }

    @Test void reportFilterValidation() {
        assertThatThrownBy(() -> new TrafficReportService.Filter(LocalDate.of(2026, 12, 2), LocalDate.of(2026, 12, 1), null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TrafficReportService.Filter(LocalDate.of(2024, 1, 1), LocalDate.of(2026, 1, 1), null, null, null, null, null))
                .hasMessageContaining("year");
        TrafficReportService.Filter f = new TrafficReportService.Filter(null, LocalDate.of(2026, 12, 1), null, null, null, null, null);
        assertThat(f.from()).isEqualTo(LocalDate.of(2026, 11, 2));
    }

    @Test void csvCellsAreSafe() {
        assertThat(com.braify.feature.traffic.controller.TrafficController.csv("=HYPERLINK(\"x\")")).isEqualTo("\"'=HYPERLINK(\"\"x\"\")\"");
        assertThat(com.braify.feature.traffic.controller.TrafficController.csv("Nairobi, Kenya")).isEqualTo("\"Nairobi, Kenya\"");
        assertThat(com.braify.feature.traffic.controller.TrafficController.csv(null)).isEqualTo("");
    }

    /** Regression: the unique-count expression compares with null (List.of rejects null → 500 on /summary). */
    @Test void uniqueCountExpressionAllowsNull() {
        org.bson.Document d = TrafficReportService.size("$ips");
        assertThat(d.toJson()).contains("$filter").contains("\"$ne\": [\"$$this\", null]");
    }

    /** Regression: the summary sends the filter to the raw driver — it must contain only BSON-encodable values. */
    @Test void reportFilterIsEncodableByTheRawDriver() {
        TrafficReportService svc = new TrafficReportService(mock(MongoTemplate.class));
        var f = new TrafficReportService.Filter(LocalDate.of(2026, 11, 1), LocalDate.of(2026, 11, 30), AccessEvent.Type.SIGN_IN,
                "org1", "ke", "Nairobi County", "41.90");
        org.bson.Document q = org.springframework.data.mongodb.core.query.Query.query(svc.criteria(f)).getQueryObject();
        String json = q.toJson(org.bson.json.JsonWriterSettings.builder().build(),
                new org.bson.codecs.DocumentCodec(com.mongodb.MongoClientSettings.getDefaultCodecRegistry()));
        assertThat(json).contains("\"type\": \"SIGN_IN\"").contains("\"countryCode\": \"KE\"").contains("regularExpression");
    }
}
