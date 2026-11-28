package com.braify;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.TimeZone;

@SpringBootApplication
// proxyTargetClass = true forces CGLIB (subclass) proxies for @Async beans.
// ESignEmailService is @Async AND implements InternalTemplateProvider; without this,
// Spring would create a JDK interface proxy that is not injectable by its concrete type.
@EnableAsync(proxyTargetClass = true)
@EnableScheduling
public class PdfGeneratorApplication {
    public static void main(String[] args) {
        // Force the JVM to UTC so that LocalDateTime.now() always stores UTC,
        // regardless of the host machine's OS timezone. Without this, a server
        // running in UTC+5:30 stores IST time in LocalDateTime fields, and the
        // frontend's UTC-aware parsing (parseUtc / 'Z' suffix) then double-shifts
        // the time by +5:30.
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        // SSRF / DNS rebinding: OutboundTargetGuard resolves a tenant URL and checks the
        // addresses, then the HTTP client resolves it again to connect. Pinning the JVM's
        // positive DNS cache (ignoring the record's TTL) makes the second lookup return the
        // addresses that were checked, so a TTL-0 record can't switch to an internal IP in between.
        java.security.Security.setProperty("networkaddress.cache.ttl", "60");
        SpringApplication.run(PdfGeneratorApplication.class, args);
    }
}
