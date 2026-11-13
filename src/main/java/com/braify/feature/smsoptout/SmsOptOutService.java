package com.braify.feature.smsoptout;

import com.braify.feature.esign.service.ESignSmsService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Set;

/** Carrier-style STOP / START keywords for outbound SMS (e-sign reminders). */
@Slf4j
@Service
@RequiredArgsConstructor
public class SmsOptOutService {

    static final Set<String> STOP  = Set.of("STOP", "STOPALL", "UNSUBSCRIBE", "CANCEL", "END", "QUIT", "OPTOUT");
    static final Set<String> START = Set.of("START", "UNSTOP", "YES", "OPTIN");

    private final MongoTemplate mongoTemplate;

    public boolean isOptedOut(String phone) {
        String p = normalize(phone);
        return p != null && mongoTemplate.findById(p, SmsOptOut.class) != null;
    }

    /** E.164, or null when blank / not an international number (inbound senders can be short codes). */
    static String normalize(String phone) {
        try {
            return ESignSmsService.normalizePhone(phone);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Applies an inbound message. Only the first word counts, case-insensitive.
     *
     * @return "OPTED_OUT", "OPTED_IN" or "IGNORED"
     */
    public String handleInbound(String from, String body) {
        String phone = normalize(from);
        if (phone == null || body == null) return "IGNORED";
        String word = body.trim().split("\\s+")[0].replaceAll("[^A-Za-z]", "").toUpperCase(Locale.ROOT);
        if (STOP.contains(word)) {
            mongoTemplate.save(SmsOptOut.builder().phone(phone).keyword(word).createdAt(LocalDateTime.now()).build());
            log.info("SMS opt-out recorded for {}", mask(phone));
            return "OPTED_OUT";
        }
        if (START.contains(word)) {
            mongoTemplate.remove(new org.springframework.data.mongodb.core.query.Query(
                    org.springframework.data.mongodb.core.query.Criteria.where("_id").is(phone)), SmsOptOut.class);
            log.info("SMS opt-in recorded for {}", mask(phone));
            return "OPTED_IN";
        }
        return "IGNORED";
    }

    private static String mask(String phone) {
        return phone.length() <= 4 ? "****" : "***" + phone.substring(phone.length() - 4);
    }
}
