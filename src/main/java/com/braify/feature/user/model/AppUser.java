package com.braify.feature.user.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.CreatedBy;
import org.springframework.data.annotation.CreatedDate;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.LastModifiedDate;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "users")
public class AppUser {

    @Id
    private String id;

    @Indexed(unique = true)
    private String email;

    /** BCrypt hashed password */
    private String password;

    private String firstName;
    private String lastName;

    private Role role;

    /** null for PLATFORM_ADMIN */
    @Indexed
    private String organizationId;

    private boolean active = true;

    /** Set to true until the user completes the invite / password-reset flow */
    private boolean mustChangePassword = false;

    // ── Password policy / lockout (enforced from platform security settings) ────

    /** When the password was last set/changed — used for expiry enforcement. */
    private LocalDateTime passwordChangedAt;

    /**
     * Who chose the current password, for signer-inbox access:
     * <ul>
     *   <li>{@code false} — set by an admin (user create/update with a password, seeded admin):
     *       the admin knows it, so a password sign-in must confirm the mailbox with an email code.</li>
     *   <li>{@code true} — set by the user via invite/reset link or in an email-verified session.</li>
     *   <li>{@code null} — account predates this flag; treated as user-chosen.</li>
     * </ul>
     */
    private Boolean passwordMailboxVerified;

    /** Most-recent previous BCrypt password hashes, for re-use restriction. Newest first. */
    @Builder.Default
    private List<String> previousPasswords = new ArrayList<>();

    /** Consecutive failed login attempts since the last success. */
    @Builder.Default
    private int failedLoginAttempts = 0;

    /**
     * Wrong two-factor codes at sign-in since the last correct one. Kept apart from
     * {@link #failedLoginAttempts}, which a correct password resets — otherwise someone who
     * knows the password could guess codes forever by signing in again between guesses.
     */
    @Builder.Default
    private int mfaFailedAttempts = 0;

    /** When set and in the future, login is blocked until this time (account lockout). */
    private LocalDateTime lockedUntil;

    /** StoredFile id of the profile picture (purpose AVATAR); null when none. */
    private String profilePictureFileId;

    /** LEGACY base64 data-URL profile picture — read only until LegacyFileMigration moves it. */
    private String profilePicture;

    /** URL to show the profile picture: the public file link, else the legacy data URL, else null. */
    public String avatarUrl() {
        if (profilePictureFileId != null) return "/api/public/files/" + profilePictureFileId;
        return profilePicture;
    }

    /** Optional short bio / display note */
    private String bio;

    /** ID of the AppUser (admin) who created this account; null for self-registered / system-created accounts. */
    @CreatedBy
    private String createdBy;

    // ── MFA / 2FA (TOTP) ───────────────────────────────────────────────────────
    // Enrollment is PRESERVED across org-level MFA policy toggles — disabling the
    // org policy never clears these fields; only the user self-disabling does.

    /** True once the user has completed TOTP enrollment. */
    @Builder.Default
    private boolean mfaEnabled = false;

    /** AES-GCM-encrypted base32 TOTP secret (via EncryptionService); null until enrolled. */
    private String mfaSecret;

    /** AES-encrypted base32 secret held during enrollment, before the first code is verified. */
    private String mfaPendingSecret;

    /** BCrypt-hashed one-time recovery codes (consumed on use). */
    @Builder.Default
    private List<String> mfaRecoveryCodes = new ArrayList<>();

    private LocalDateTime mfaEnrolledAt;

    @CreatedDate
    private LocalDateTime createdAt;

    @LastModifiedDate
    private LocalDateTime updatedAt;

    public enum Role {
        PLATFORM_ADMIN, ORG_ADMIN, ADMIN, USER, SIGNER
    }

    public String getFullName() {
        return firstName + " " + lastName;
    }
}
