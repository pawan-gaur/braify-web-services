package com.braify.feature.user.dto;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/**
 * Profile overview for one user: account/security facts, what they have created, and their recent
 * activity. Sections the viewer may not see elsewhere are {@code null} (see {@code UserSummaryService}).
 */
@Data
@Builder
public class UserSummaryResponse {

    /** Features of the user's organisation — the UI shows only the matching stats. */
    private List<String> features;

    // ── Account & security ──────────────────────────────────────────────────
    private boolean mfaEnabled;
    private LocalDateTime mfaEnrolledAt;
    private LocalDateTime passwordChangedAt;
    private LocalDateTime lastLoginAt;      // newest session start
    private LocalDateTime lastActiveAt;     // newest session use
    private long activeSessions;
    /** Set while the account is locked by too many wrong passwords. */
    private LocalDateTime lockedUntil;

    // ── Work ────────────────────────────────────────────────────────────────
    private long pdfTemplates;
    private long emailTemplates;
    /** Null when the viewer can't see this user's e-sign documents. */
    private ESignStats esign;
    private List<RecentDocument> recentDocuments;

    /** Null when the viewer can't see this user's audit entries. */
    private List<ActivityItem> recentActivity;

    @Data @Builder
    public static class ESignStats {
        private long total;
        private long drafts;
        private long awaiting;      // PENDING, IN_REVIEW, PARTIALLY_SIGNED
        private long completed;     // SIGNED, COMPLETED
        private long closed;        // EXPIRED, CANCELLED
        private Map<String, Long> byStatus;
    }

    @Data @Builder
    public static class RecentDocument {
        private String id;
        private String title;
        private String status;
        private String clientName;
        private int signatories;
        private LocalDateTime createdAt;
    }

    @Data @Builder
    public static class ActivityItem {
        private String id;
        private String action;
        private String resourceType;
        private String resourceName;
        private String outcome;
        private LocalDateTime timestamp;
    }
}
