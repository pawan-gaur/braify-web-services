package com.braify.feature.traffic.service;

import com.braify.feature.support.service.ErrorReporter;
import com.braify.shared.ClientIp;
import com.maxmind.db.Reader;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.GZIPInputStream;

/**
 * IP → country / region / city from a local MaxMind-format database (DB-IP "IP to City Lite",
 * CC BY 4.0 — attribution "IP Geolocation by DB-IP" is shown on the traffic page and the privacy
 * policy). Lookups never leave the server.
 *
 * <p>The file lives at {@code app.geoip.db-path}. When it's missing on startup, and on the 5th of
 * every month (DB-IP publishes monthly), the free database is downloaded, validated and swapped in
 * atomically. Each backend instance keeps its own copy. Without a database every lookup returns
 * {@code null} and events are stored without a location.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class GeoIpService {

    private static final java.util.regex.Pattern IP_LITERAL = java.util.regex.Pattern.compile("[0-9a-fA-F:.]{2,45}");

    static final String DOWNLOAD_URL = "https://download.db-ip.com/free/dbip-city-lite-%s.mmdb.gz";

    private final ErrorReporter errorReporter;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(20))
            .followRedirects(HttpClient.Redirect.NORMAL).build();

    @Value("${app.geoip.db-path:geoip/dbip-city-lite.mmdb}")
    private String dbPath = "geoip/dbip-city-lite.mmdb";

    @Value("${app.geoip.auto-download:true}")
    private boolean autoDownload = true;

    private volatile Reader reader;
    private volatile LocalDateTime loadedAt;
    private volatile String buildDate;
    private volatile String lastError;
    private final AtomicBoolean downloading = new AtomicBoolean(false);

    /** Location of an IP. Any field may be null. */
    public record Geo(String countryCode, String country, String region, String city, Double latitude, Double longitude) {
        public static final Geo LOCAL = new Geo("--", "Local / private network", null, null, null, null);
    }

    public record Status(boolean loaded, String path, String buildDate, LocalDateTime loadedAt, boolean downloading,
                         String lastError, String attribution) {}

    @EventListener(ApplicationReadyEvent.class)
    public void init() {
        if (!open(new File(dbPath)) && autoDownload) {
            Thread t = new Thread(this::refreshQuietly, "geoip-download");
            t.setDaemon(true);
            t.start();
        }
    }

    @Scheduled(cron = "0 30 3 5 * *", zone = "UTC")
    public void monthlyRefresh() {
        if (autoDownload) refreshQuietly();
    }

    private void refreshQuietly() {
        try {
            refresh();
        } catch (Exception e) {
            lastError = e.getMessage();
            log.warn("GeoIP database download failed: {}", e.getMessage());
            errorReporter.reportJob("GeoIP database download", e);
        }
    }

    /** Downloads this month's (or last month's) DB-IP Lite city database and swaps it in. */
    public synchronized Status refresh() throws IOException, InterruptedException {
        if (!downloading.compareAndSet(false, true)) return status();
        try {
            Path target = Path.of(dbPath).toAbsolutePath();
            Files.createDirectories(target.getParent());
            IOException last = null;
            for (YearMonth ym : List.of(YearMonth.now(ZoneOffset.UTC), YearMonth.now(ZoneOffset.UTC).minusMonths(1))) {
                Path gz = target.resolveSibling(target.getFileName() + ".download.gz");
                Path tmp = target.resolveSibling(target.getFileName() + ".download");
                try {
                    HttpResponse<Path> res = http.send(HttpRequest.newBuilder(URI.create(String.format(DOWNLOAD_URL, ym)))
                            .timeout(Duration.ofMinutes(10)).header("User-Agent", "braify-geoip/1.0").GET().build(),
                            HttpResponse.BodyHandlers.ofFile(gz));
                    if (res.statusCode() != 200) { last = new IOException("HTTP " + res.statusCode() + " for " + ym); continue; }
                    try (InputStream in = new GZIPInputStream(Files.newInputStream(gz)); OutputStream out = Files.newOutputStream(tmp)) {
                        in.transferTo(out);
                    }
                    try (Reader check = new Reader(tmp.toFile())) {   // validate before replacing the live file
                        String type = check.getMetadata().getDatabaseType();
                        if (type == null || !type.toLowerCase().contains("city")) throw new IOException("unexpected database type " + type);
                    }
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    open(target.toFile());
                    lastError = null;
                    log.info("GeoIP database updated to DB-IP Lite {} ({})", ym, target);
                    return status();
                } catch (IOException e) {
                    last = e;
                } finally {
                    Files.deleteIfExists(gz);
                    Files.deleteIfExists(tmp);
                }
            }
            throw last != null ? last : new IOException("download failed");
        } finally {
            downloading.set(false);
        }
    }

    /** Opens (or reopens) the database file; false when it doesn't exist or is invalid. */
    boolean open(File file) {
        if (!file.isFile()) {
            log.info("GeoIP database not found at {} — locations stay empty until it is downloaded", file.getAbsolutePath());
            return false;
        }
        try {
            Reader next = new Reader(file);
            Reader previous = reader;
            reader = next;
            loadedAt = LocalDateTime.now();
            buildDate = LocalDateTime.ofInstant(Instant.ofEpochMilli(next.getMetadata().getBuildDate().getTime()), ZoneOffset.UTC)
                    .toLocalDate().toString();
            if (previous != null) {
                try { previous.close(); } catch (IOException ignored) { /* in-flight lookups fall back to null */ }
            }
            return true;
        } catch (IOException e) {
            lastError = e.getMessage();
            log.warn("GeoIP database at {} can't be opened: {}", file.getAbsolutePath(), e.getMessage());
            return false;
        }
    }

    /** Location for an IP, {@link Geo#LOCAL} for private addresses, null when unknown / no database. */
    public Geo lookup(String ip) {
        if (ip == null || ip.isBlank() || !IP_LITERAL.matcher(ip.trim()).matches()) return null;   // never resolve host names
        if (!ClientIp.isPublic(ip.trim())) return Geo.LOCAL;
        Reader r = reader;
        if (r == null) return null;
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> rec = r.get(InetAddress.getByName(ip.trim()), Map.class);
            return rec == null ? null : toGeo(rec);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    static Geo toGeo(Map<String, Object> rec) {
        Map<String, Object> country = (Map<String, Object>) rec.get("country");
        Map<String, Object> city = (Map<String, Object>) rec.get("city");
        Map<String, Object> location = (Map<String, Object>) rec.get("location");
        List<Object> subdivisions = (List<Object>) rec.get("subdivisions");
        String region = subdivisions != null && !subdivisions.isEmpty() ? name((Map<String, Object>) subdivisions.get(0)) : null;
        return new Geo(
                country != null ? (String) country.get("iso_code") : null,
                name(country),
                region,
                name(city),
                location != null ? number(location.get("latitude")) : null,
                location != null ? number(location.get("longitude")) : null);
    }

    @SuppressWarnings("unchecked")
    private static String name(Map<String, Object> m) {
        if (m == null) return null;
        Map<String, Object> names = (Map<String, Object>) m.get("names");
        return names != null ? (String) names.get("en") : null;
    }

    private static Double number(Object o) {
        return o instanceof Number n ? n.doubleValue() : null;
    }

    public Status status() {
        return new Status(reader != null, Path.of(dbPath).toAbsolutePath().toString(), buildDate, loadedAt, downloading.get(),
                lastError, "IP Geolocation by DB-IP (https://db-ip.com), CC BY 4.0");
    }

    @PreDestroy
    void close() throws IOException {
        if (reader != null) reader.close();
    }
}
