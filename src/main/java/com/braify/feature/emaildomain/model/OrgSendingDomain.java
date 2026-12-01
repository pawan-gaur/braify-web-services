package com.braify.feature.emaildomain.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * An organisation's own sending domain on the platform's Resend account. Once Resend has verified
 * the DNS records, the organisation's emails go out from {@link #fromEmail} (e.g.
 * billing@mail.edencare.com) instead of the Braify address. One domain per organisation; a domain
 * can belong to only one organisation.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "org_sending_domains")
public class OrgSendingDomain {

    /** Mirrors Resend's domain status. Only VERIFIED is used for sending. */
    public enum Status {
        NOT_STARTED, PENDING, VERIFIED, FAILED, TEMPORARY_FAILURE;

        public static Status fromResend(String s) {
            if (s == null) return NOT_STARTED;
            return switch (s.toLowerCase()) {
                case "verified" -> VERIFIED;
                case "pending" -> PENDING;
                case "failed" -> FAILED;
                case "temporary_failure" -> TEMPORARY_FAILURE;
                default -> NOT_STARTED;
            };
        }
    }

    @Id
    private String id;
    @Indexed(unique = true)
    private String orgId;
    /** Lower-case, e.g. mail.edencare.com. */
    @Indexed(unique = true)
    private String domain;
    private String resendDomainId;
    private String region;
    private Status status;
    @Builder.Default
    private List<DnsRecord> records = new ArrayList<>();

    /** Sender on this domain, e.g. noreply@mail.edencare.com. */
    private String fromEmail;
    private String fromName;
    private String replyTo;
    /** Turn sending from the domain off without removing it. */
    @Builder.Default
    private boolean enabled = true;

    /** Problem reported by Resend, or a send the provider rejected. */
    private String lastError;
    private LocalDateTime lastCheckedAt;
    /** Keep re-checking a pending domain until this time (Resend gives up after 72 hours). */
    private LocalDateTime checkUntil;
    private LocalDateTime verifiedAt;
    private LocalDateTime createdAt;
    private String createdBy;
    private LocalDateTime updatedAt;
    private String updatedBy;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DnsRecord {
        /** SPF, DKIM, MX (Resend's purpose label). */
        private String record;
        private String type;
        private String name;
        private String value;
        private String ttl;
        private Integer priority;
        private String status;
    }
}
