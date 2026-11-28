package com.braify.feature.auth.controller;

import com.braify.feature.auth.dto.LoginRequest;
import com.braify.feature.auth.dto.LoginResponse;
import com.braify.feature.auth.dto.MfaCodeRequest;
import com.braify.feature.auth.dto.MfaRecoveryCodesResponse;
import com.braify.feature.auth.dto.MfaSetupResponse;
import com.braify.feature.auth.dto.MfaStatusResponse;
import com.braify.feature.auth.dto.MfaVerifyRequest;
import com.braify.feature.auth.dto.OtpRequest;
import com.braify.feature.auth.dto.OtpVerifyRequest;
import com.braify.feature.signer.service.EmailOtpService;
import com.braify.feature.signup.dto.SignupRequest;
import com.braify.feature.signup.service.SignupService;
import com.braify.feature.auth.service.MfaService;
import com.braify.feature.user.dto.UserResponse;
import com.braify.feature.user.model.AppUser;
import com.braify.feature.auth.model.InvitationToken;
import com.braify.feature.user.repository.AppUserRepository;
import com.braify.feature.auth.repository.InvitationTokenRepository;
import com.braify.security.JwtUtil;
import com.braify.security.UserDetailsImpl;
import com.braify.feature.auth.service.AuthService;
import com.braify.feature.auth.service.EmailInviteService;
import com.braify.feature.user.service.UserService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.web.bind.annotation.*;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Map;
import com.braify.feature.audit.model.AuditLog;

@Slf4j
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;
    private final JwtUtil jwtUtil;
    private final InvitationTokenRepository tokenRepository;
    private final AppUserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final EmailInviteService emailInviteService;
    private final UserService userService;
    private final MfaService mfaService;
    private final com.braify.feature.auth.service.PasswordPolicyService passwordPolicyService;
    private final EmailOtpService emailOtpService;
    private final SignupService signupService;
    private final com.braify.feature.session.service.SessionService sessionService;
    private final com.braify.feature.audit.service.AuditLogService auditLogService;

    /** Name of the httpOnly refresh-token cookie. Scoped to /api/auth so it is only ever sent to auth endpoints. */
    private static final String REFRESH_COOKIE = "refresh_token";
    private static final String REFRESH_COOKIE_PATH = "/api/auth";

    @Value("${app.cookie-secure:false}")
    private boolean cookieSecure;

    @Value("${jwt.refresh-token-hours:9}")
    private int refreshTokenHours;

    @PostMapping("/login")
    public ResponseEntity<LoginResponse> login(@Valid @RequestBody LoginRequest req,
                                               HttpServletRequest httpReq,
                                               HttpServletResponse httpRes) {
        log.info("POST /api/auth/login email='{}'", req.getEmail());
        String ip = extractClientIp(httpReq);
        AuthService.LoginResult result = authService.login(req, ip);
        setRefreshCookie(httpRes, result.refreshToken());   // no-op for the MFA-challenge response
        return ResponseEntity.ok(result.response());
    }

    /**
     * Exchanges the httpOnly refresh cookie for a fresh access token (rotating both).
     * Public — the cookie is the credential. Returns 401 (and clears the cookie) when
     * the session is gone, so the client falls back to /login.
     */
    @PostMapping("/refresh")
    public ResponseEntity<?> refresh(@CookieValue(name = REFRESH_COOKIE, required = false) String refreshToken,
                                     HttpServletResponse httpRes) {
        try {
            AuthService.LoginResult result = authService.refresh(refreshToken);
            setRefreshCookie(httpRes, result.refreshToken());
            return ResponseEntity.ok(result.response());
        } catch (RuntimeException ex) {
            log.info("Refresh rejected: {}", ex.getMessage());
            clearRefreshCookie(httpRes);
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of(
                    "status",    HttpStatus.UNAUTHORIZED.value(),
                    "message",   "Session expired. Please log in again.",
                    "timestamp", Instant.now().toString()));
        }
    }

    // ── Email OTP sign-in ────────────────────────────────────────────────────

    /**
     * Emails a one-time sign-in code. Public. Always answers 200 with the same body so the
     * endpoint never reveals whether the email belongs to an account or a signer.
     */
    @PostMapping("/otp/request")
    public ResponseEntity<Map<String, Object>> requestOtp(@Valid @RequestBody OtpRequest req,
                                                          HttpServletRequest httpReq) {
        log.info("POST /api/auth/otp/request email='{}'", req.getEmail());
        authService.requestLoginOtp(req.getEmail(), extractClientIp(httpReq), httpReq.getHeader("User-Agent"));
        return ResponseEntity.ok(Map.of(
                "message", "If this email can sign in, a code is on its way.",
                "resendAfterSeconds", emailOtpService.getResendSeconds(),
                "ttlMinutes", emailOtpService.getTtlMinutes()));
    }

    /**
     * Completes an email-OTP sign-in. Same response contract as {@code /login}: a session
     * (token + refresh cookie), or {@code mfaRequired} + {@code mfaToken} for a Braify user
     * whose MFA policy applies. {@code accountType} tells the client which app to open.
     */
    @PostMapping("/otp/verify")
    public ResponseEntity<LoginResponse> verifyOtp(@Valid @RequestBody OtpVerifyRequest req,
                                                   HttpServletRequest httpReq,
                                                   HttpServletResponse httpRes) {
        log.info("POST /api/auth/otp/verify email='{}'", req.getEmail());
        AuthService.LoginResult result = authService.loginWithOtp(
                req.getEmail(), req.getCode(), req.getDeviceInfo(), extractClientIp(httpReq));
        setRefreshCookie(httpRes, result.refreshToken());
        return ResponseEntity.ok(result.response());
    }

    // ── Instant self-serve sign-up ──────────────────────────────────────────

    /**
     * Step 1: validates the sign-up form and emails a verification code. Public. Unlike login,
     * this tells the user when the email is already registered (409), as sign-up forms do.
     */
    /** Public: whether instant sign-up is open (the page shows "contact sales" when it isn't). */
    @GetMapping("/signup/status")
    public Map<String, Object> signupStatus() {
        return Map.of("open", signupService.isOpen());
    }

    @PostMapping("/signup/start")
    public ResponseEntity<Map<String, Object>> signupStart(@Valid @RequestBody SignupRequest req,
                                                           HttpServletRequest httpReq) {
        log.info("POST /api/auth/signup/start email='{}'", req.getEmail());
        signupService.start(req, httpReq.getHeader("User-Agent"), extractClientIp(httpReq));
        return ResponseEntity.ok(Map.of(
                "message", "We've emailed you a verification code.",
                "resendAfterSeconds", emailOtpService.getResendSeconds(),
                "ttlMinutes", emailOtpService.getTtlMinutes()));
    }

    /**
     * Step 2: verifies the code, creates the organisation (FREE plan) and its ORG_ADMIN, and
     * signs them in — same response contract as {@code /login}.
     */
    @PostMapping("/signup/complete")
    public ResponseEntity<LoginResponse> signupComplete(@Valid @RequestBody SignupRequest req,
                                                        HttpServletRequest httpReq,
                                                        HttpServletResponse httpRes) {
        log.info("POST /api/auth/signup/complete email='{}'", req.getEmail());
        AuthService.LoginResult result = signupService.complete(req, extractClientIp(httpReq));
        setRefreshCookie(httpRes, result.refreshToken());
        return ResponseEntity.ok(result.response());
    }

    // ── MFA ───────────────────────────────────────────────────────────────────

    /** Step 2 of login when MFA is required. Public (no session yet) — the mfaToken authorises it. */
    @PostMapping("/login/mfa")
    public ResponseEntity<LoginResponse> loginMfa(@RequestBody MfaVerifyRequest req,
                                                  HttpServletRequest httpReq,
                                                  HttpServletResponse httpRes) {
        log.info("POST /api/auth/login/mfa");
        AuthService.LoginResult result = authService.verifyMfaAndLogin(req, extractClientIp(httpReq));
        setRefreshCookie(httpRes, result.refreshToken());
        return ResponseEntity.ok(result.response());
    }

    /** Begin enrollment — returns the QR + secret. Requires an authenticated session. */
    @PostMapping("/mfa/setup")
    public ResponseEntity<MfaSetupResponse> mfaSetup(Authentication auth) {
        return ResponseEntity.ok(mfaService.setup(currentUser(auth)));
    }

    /** Verify the first code and turn MFA on — returns one-time recovery codes. */
    @PostMapping("/mfa/enable")
    public ResponseEntity<MfaRecoveryCodesResponse> mfaEnable(@RequestBody MfaCodeRequest req,
                                                              Authentication auth) {
        return ResponseEntity.ok(new MfaRecoveryCodesResponse(
                mfaService.enable(currentUser(auth), req.getCode())));
    }

    /** Turn MFA off (rejected if the org policy is REQUIRED). */
    @PostMapping("/mfa/disable")
    public ResponseEntity<Void> mfaDisable(@RequestBody MfaCodeRequest req, Authentication auth,
                                           jakarta.servlet.http.HttpServletRequest http) {
        AppUser me = currentUser(auth);
        mfaService.disable(me, req.getCode());
        // Turning off a second factor ends every other session (keeps this one).
        Object jti = http.getAttribute(com.braify.config.RequestLoggingFilter.SESSION_ID_ATTR);
        sessionService.revokeAllMyOtherSessions(me, jti instanceof String j ? j : null);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/mfa/status")
    public ResponseEntity<MfaStatusResponse> mfaStatus(Authentication auth) {
        return ResponseEntity.ok(mfaService.status(currentUser(auth)));
    }

    @PostMapping("/mfa/recovery-codes/regenerate")
    public ResponseEntity<MfaRecoveryCodesResponse> mfaRegenerate(@RequestBody MfaCodeRequest req,
                                                                  Authentication auth) {
        return ResponseEntity.ok(new MfaRecoveryCodesResponse(
                mfaService.regenerateRecoveryCodes(currentUser(auth), req.getCode())));
    }

    private AppUser currentUser(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }

    /**
     * The client IP as forwarded by nginx — see {@link com.braify.shared.ClientIp}.
     */
    private String extractClientIp(HttpServletRequest request) {
        return com.braify.shared.ClientIp.of(request);
    }

    @PostMapping("/logout")
    public ResponseEntity<Void> logout(@RequestHeader(value = "Authorization", required = false) String authHeader,
                                       HttpServletResponse httpRes) {
        log.info("POST /api/auth/logout");
        if (authHeader != null && authHeader.startsWith("Bearer ")) {
            try {
                String jti = jwtUtil.extractJti(authHeader.substring(7));
                authService.logout(jti);
            } catch (Exception e) {
                // Access token may already be expired — nothing to revoke by jti, but we still
                // clear the cookie below so the client is fully logged out.
                log.debug("Logout: could not parse access-token jti: {}", e.getMessage());
            }
        }
        clearRefreshCookie(httpRes);
        log.info("Logout successful");
        return ResponseEntity.noContent().build();
    }

    // ── Refresh-cookie helpers ──────────────────────────────────────────────

    /** Sets the rotating refresh token as an httpOnly cookie. No-op when {@code rawToken} is null. */
    private void setRefreshCookie(HttpServletResponse res, String rawToken) {
        if (rawToken == null) return;
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE, rawToken)
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path(REFRESH_COOKIE_PATH)
                .maxAge(Duration.ofHours(refreshTokenHours))
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    /** Expires the refresh cookie (logout / failed refresh). */
    private void clearRefreshCookie(HttpServletResponse res) {
        ResponseCookie cookie = ResponseCookie.from(REFRESH_COOKIE, "")
                .httpOnly(true)
                .secure(cookieSecure)
                .sameSite("Lax")
                .path(REFRESH_COOKIE_PATH)
                .maxAge(0)
                .build();
        res.addHeader(HttpHeaders.SET_COOKIE, cookie.toString());
    }

    /** Returns the current user's full profile. */
    @GetMapping("/me")
    public ResponseEntity<UserResponse> me(Authentication auth) {
        log.debug("GET /api/auth/me");
        UserDetailsImpl ud = (UserDetailsImpl) auth.getPrincipal();
        UserResponse resp = userService.toResponse(ud.getAppUser());
        // Re-derived on every load so a page refresh can't skip the forced MFA set-up.
        resp.setMustSetupMfa(mfaService.requirementAtLogin(ud.getAppUser()) == MfaService.MfaRequirement.MUST_SETUP);
        return ResponseEntity.ok(resp);
    }

    // ── Invite / Password reset ──────────────────────────────────────────────

    /**
     * Validate an invitation or password-reset token.
     * Returns the user's email so the frontend can pre-fill it.
     */
    @GetMapping("/validate-token")
    public ResponseEntity<Map<String, Object>> validateToken(@RequestParam String token) {
        log.info("GET /api/auth/validate-token");
        InvitationToken it = tokenRepository.findByTokenAndUsedFalse(token)
                .orElseThrow(() -> new IllegalArgumentException("Invalid or expired token"));
        if (it.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalArgumentException("Token has expired");
        }
        AppUser user = userRepository.findById(it.getUserId())
                .orElseThrow(() -> new RuntimeException("User not found"));
        return ResponseEntity.ok(Map.of(
                "email", user.getEmail(),
                "firstName", user.getFirstName(),
                "type", it.getType().name()
        ));
    }

    /**
     * Accept an invitation — set the password for the first time.
     * Body: { token, password }
     */
    @PostMapping("/accept-invite")
    public ResponseEntity<Map<String, String>> acceptInvite(@RequestBody Map<String, String> body) {
        log.info("POST /api/auth/accept-invite");
        String rawToken = body.get("token");
        String newPassword = body.get("password");
        if (rawToken == null || newPassword == null) {
            log.warn("Accept-invite validation failed: token or password missing");
            throw new IllegalArgumentException("Token and a password are required");
        }

        InvitationToken it = tokenRepository.findByTokenAndUsedFalse(rawToken)
                .orElseThrow(() -> new IllegalArgumentException("Invalid or expired token"));
        if (it.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalArgumentException("Invitation link has expired. Please ask an admin to resend the invite.");
        }
        if (it.getType() != InvitationToken.TokenType.INVITE) {
            throw new IllegalArgumentException("Invalid token type");
        }

        AppUser user = userRepository.findById(it.getUserId())
                .orElseThrow(() -> new RuntimeException("User not found"));
        // Enforce platform password policy (length / complexity / re-use) + history.
        passwordPolicyService.applyNewPassword(user, newPassword);
        user.setMustChangePassword(false);
        user.setPasswordMailboxVerified(true);   // set via an emailed link
        userRepository.save(user);

        it.setUsed(true);
        it.setUsedAt(LocalDateTime.now());
        tokenRepository.save(it);

        auditLogService.log(user.getId(), user.getEmail(),
                AuditLog.Action.PASSWORD_CHANGED, AuditLog.ResourceType.USER,
                0, Map.of("via", "invitation accepted"), user.getEmail(), user.getOrganizationId());

        log.info("Invite accepted for user '{}'", user.getEmail());
        return ResponseEntity.ok(Map.of("message", "Password set successfully. You can now log in."));
    }

    /**
     * Request a password-reset email.
     * Body: { email }
     * Always returns 200 so we don't leak whether an email is registered.
     */
    @PostMapping("/forgot-password")
    public ResponseEntity<Map<String, String>> forgotPassword(@RequestBody Map<String, String> body) {
        log.info("POST /api/auth/forgot-password");
        String email = body.get("email");
        // Case-insensitive, like login and code sign-in (a mixed-case stored email still gets its link).
        authService.findUserByEmail(email).ifPresent(user -> {
            if (user.isActive()) {
                emailInviteService.sendPasswordReset(user);
            }
        });
        return ResponseEntity.ok(Map.of("message",
                "If that email is registered you'll receive a reset link shortly."));
    }

    /**
     * Complete a password reset.
     * Body: { token, password }
     */
    @PostMapping("/reset-password")
    public ResponseEntity<Map<String, String>> resetPassword(@RequestBody Map<String, String> body) {
        log.info("POST /api/auth/reset-password");
        String rawToken = body.get("token");
        String newPassword = body.get("password");
        if (rawToken == null || newPassword == null) {
            log.warn("Reset-password validation failed: token or password missing");
            throw new IllegalArgumentException("Token and a password are required");
        }

        InvitationToken it = tokenRepository.findByTokenAndUsedFalse(rawToken)
                .orElseThrow(() -> new IllegalArgumentException("Invalid or expired token"));
        if (it.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new IllegalArgumentException("Reset link has expired. Please request a new one.");
        }
        if (it.getType() != InvitationToken.TokenType.PASSWORD_RESET) {
            throw new IllegalArgumentException("Invalid token type");
        }

        AppUser user = userRepository.findById(it.getUserId())
                .orElseThrow(() -> new RuntimeException("User not found"));
        // Enforce platform password policy (length / complexity / re-use) + history.
        passwordPolicyService.applyNewPassword(user, newPassword);
        user.setMustChangePassword(false);
        user.setPasswordMailboxVerified(true);   // set via an emailed link
        // A reset proves mailbox ownership: lift any lockout from earlier wrong passwords.
        user.setFailedLoginAttempts(0);
        user.setLockedUntil(null);
        userRepository.save(user);

        it.setUsed(true);
        it.setUsedAt(LocalDateTime.now());
        tokenRepository.save(it);

        // "I think I was hacked → reset password" must sign the other party out everywhere.
        int ended = sessionService.revokeAllForUser(user.getId(), "Password reset");
        auditLogService.log(user.getId(), user.getEmail(),
                AuditLog.Action.PASSWORD_CHANGED, AuditLog.ResourceType.USER,
                0, Map.of("via", "reset link", "sessionsEnded", ended), user.getEmail(), user.getOrganizationId());

        log.info("Password reset completed for user '{}'", user.getEmail());
        return ResponseEntity.ok(Map.of("message", "Password reset successfully. You can now log in."));
    }
}
