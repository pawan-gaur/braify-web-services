package com.braify.feature.smsoptout;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.security.MessageDigest;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * Inbound SMS webhook for STOP / START replies. Point the provider's "incoming message" webhook at
 * {@code https://<host>/api/public/sms/inbound?key=<SMS_INBOUND_KEY>}. Accepts Twilio
 * (form: {@code From}, {@code Body}) and Vonage (form or JSON: {@code msisdn}, {@code text}).
 * Disabled (404) until {@code app.sms.inbound-key} is set.
 */
@Tag(name = "SMS — inbound", description = "STOP / START replies from SMS providers")
@RestController
@RequestMapping("/api/public/sms")
@RequiredArgsConstructor
public class SmsInboundController {

    private final SmsOptOutService optOutService;

    @Value("${app.sms.inbound-key:}")
    private String inboundKey;

    @Operation(summary = "Inbound SMS (provider webhook)")
    @PostMapping("/inbound")
    public ResponseEntity<?> inbound(@RequestParam(value = "key", required = false) String key,
                                     HttpServletRequest req) {
        if (inboundKey == null || inboundKey.isBlank()) return ResponseEntity.notFound().build();
        if (key == null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.UTF_8), inboundKey.getBytes(StandardCharsets.UTF_8)))
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        Map<String, Object> json = readJson(req);
        String from = first(json, req, "From", "from", "msisdn");
        String body = first(json, req, "Body", "body", "text");
        String result = optOutService.handleInbound(from, body);
        // Twilio expects TwiML (or an empty 200); an empty <Response/> sends no auto-reply.
        return ResponseEntity.ok().header("Content-Type", "text/xml").header("X-Braify-Result", result).body("<Response/>");
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();

    /** JSON bodies (Vonage); form posts (Twilio) are read with getParameter instead. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> readJson(HttpServletRequest req) {
        String ct = req.getContentType();
        if (ct == null || !ct.toLowerCase().contains("json")) return null;
        try (var in = req.getInputStream()) {
            return MAPPER.readValue(in.readNBytes(16_384), Map.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static String first(Map<String, Object> json, HttpServletRequest req, String... names) {
        for (String n : names) {
            if (json != null && json.get(n) != null) return String.valueOf(json.get(n));
            String v = req.getParameter(n);
            if (v != null) return v;
        }
        return null;
    }
}
