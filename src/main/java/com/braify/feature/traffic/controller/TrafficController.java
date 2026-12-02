package com.braify.feature.traffic.controller;

import com.braify.feature.traffic.model.AccessEvent;
import com.braify.feature.traffic.service.AccessEventService;
import com.braify.feature.traffic.service.GeoIpService;
import com.braify.feature.traffic.service.TrafficReportService;
import com.braify.shared.ClientIp;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@Tag(name = "Traffic", description = "Where Braify is used from: website visitors, sign-ins, e-sign signers and API calls (Platform Admin).")
@RestController
@RequiredArgsConstructor
public class TrafficController {

    private static final int EXPORT_MAX = 50_000;

    private final TrafficReportService reports;
    private final AccessEventService   events;
    private final GeoIpService         geo;

    // ── Platform Admin ───────────────────────────────────────────────────────

    @Operation(summary = "Traffic summary: totals, per day, countries, regions, cities, devices, pages, referrers, orgs")
    @GetMapping("/api/platform/traffic/summary")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public Map<String, Object> summary(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                       @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                       @RequestParam(required = false) String type,
                                       @RequestParam(required = false) String orgId,
                                       @RequestParam(required = false) String country,
                                       @RequestParam(required = false) String region,
                                       @RequestParam(required = false) String q) {
        Map<String, Object> out = new java.util.LinkedHashMap<>(reports.summary(filter(from, to, type, orgId, country, region, q)));
        out.put("geoip", geo.status());
        out.put("importRunning", events.importRunning());
        return out;
    }

    @Operation(summary = "Access events, newest first (paged)")
    @GetMapping("/api/platform/traffic/events")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public Map<String, Object> list(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                    @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                    @RequestParam(required = false) String type,
                                    @RequestParam(required = false) String orgId,
                                    @RequestParam(required = false) String country,
                                    @RequestParam(required = false) String region,
                                    @RequestParam(required = false) String q,
                                    @RequestParam(defaultValue = "0") int page,
                                    @RequestParam(defaultValue = "50") int size) {
        return reports.events(filter(from, to, type, orgId, country, region, q), page, size);
    }

    @Operation(summary = "Access events as CSV (newest first, up to 50,000 rows)")
    @GetMapping("/api/platform/traffic/export")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public ResponseEntity<byte[]> export(@RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                         @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
                                         @RequestParam(required = false) String type,
                                         @RequestParam(required = false) String orgId,
                                         @RequestParam(required = false) String country,
                                         @RequestParam(required = false) String region,
                                         @RequestParam(required = false) String q) {
        TrafficReportService.Filter f = filter(from, to, type, orgId, country, region, q);
        StringBuilder sb = new StringBuilder("time_utc,type,action,ip,country_code,country,region,city,device,browser,os,org_id,email,api_key,document_id,path,referrer,utm_source,utm_medium,utm_campaign,visitor_id\n");
        for (AccessEvent e : reports.export(f, EXPORT_MAX)) {
            sb.append(String.join(",", List.of(csv(e.getAt()), csv(e.getType()), csv(e.getAction()), csv(e.getIp()), csv(e.getCountryCode()),
                    csv(e.getCountry()), csv(e.getRegion()), csv(e.getCity()), csv(e.getDeviceType()), csv(e.getBrowser()), csv(e.getOs()),
                    csv(e.getOrgId()), csv(e.getEmail()), csv(e.getApiKeyPrefix()), csv(e.getDocumentId()), csv(e.getPath()),
                    csv(e.getReferrer()), csv(e.getUtmSource()), csv(e.getUtmMedium()), csv(e.getUtmCampaign()), csv(e.getVisitorId())))).append('\n');
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"braify-traffic-" + f.from() + "-to-" + f.to() + ".csv\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    @Operation(summary = "Import past sign-ins and signer actions (runs in the background; safe to repeat)")
    @PostMapping("/api/platform/traffic/import-history")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public Map<String, Object> importHistory() {
        boolean started = events.importHistory();
        return Map.of("started", started, "message", started ? "Import started — refresh in a minute." : "An import is already running.");
    }

    @Operation(summary = "Download the latest GeoIP database now")
    @PostMapping("/api/platform/traffic/geoip/refresh")
    @PreAuthorize("hasRole('PLATFORM_ADMIN')")
    public GeoIpService.Status refreshGeo() throws Exception {
        return geo.refresh();
    }

    // ── Public website beacon ────────────────────────────────────────────────

    @Operation(summary = "Public website page view (beacon from braify.com pages)")
    @PostMapping("/api/public/analytics/visit")
    public ResponseEntity<Void> visit(@RequestBody(required = false) AccessEventService.Visit visit, HttpServletRequest request) {
        events.website(visit, ClientIp.of(request), request.getHeader(HttpHeaders.USER_AGENT));
        return ResponseEntity.noContent().build();
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    private static TrafficReportService.Filter filter(LocalDate from, LocalDate to, String type, String orgId,
                                                      String country, String region, String q) {
        AccessEvent.Type t = null;
        if (type != null && !type.isBlank() && !"ALL".equalsIgnoreCase(type)) {
            try { t = AccessEvent.Type.valueOf(type.trim().toUpperCase()); }
            catch (IllegalArgumentException e) { throw new IllegalArgumentException("Unknown type: " + type); }
        }
        return new TrafficReportService.Filter(from, to, t, orgId, country, region, q);
    }

    /** CSV cell; neutralises spreadsheet formulas (=, +, -, @) and quotes when needed. */
    public static String csv(Object v) {
        if (v == null) return "";
        String s = v.toString();
        if (!s.isEmpty() && "=+-@".indexOf(s.charAt(0)) >= 0) s = "'" + s;
        if (s.contains(",") || s.contains("\"") || s.contains("\n")) s = "\"" + s.replace("\"", "\"\"") + "\"";
        return s;
    }
}
