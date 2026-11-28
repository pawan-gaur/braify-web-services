package com.braify.security;

import com.braify.feature.platform.service.PlatformSettingsService;
import com.braify.feature.user.model.AppUser;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.AntPathMatcher;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerInterceptor;

import java.util.List;

/**
 * Server-side twin of the frontend forced-setup redirect: while a signed-in user must change
 * their password or enrol in 2FA, only the endpoints needed to do that (and what the app shell
 * loads quietly) are reachable. Before, the redirect was UI-only — the API was fully usable with
 * the password alone.
 */
@Component
@RequiredArgsConstructor
public class SetupRequiredInterceptor implements HandlerInterceptor {

    /** Reachable during forced setup. */
    static final List<String> ALLOWED = List.of(
            "/api/auth/**",                 // me, logout, refresh, MFA setup / enable
            "/api/profile/**",              // change password, profile, avatar
            "/api/sessions/**",
            "/api/notifications/**",        // bell (loaded by the app shell)
            "/api/billing/entitlements",    // loaded by the app shell
            "/api/storage/upload",          // avatar upload on the profile page
            "/api/storage/*/url");
    /** Platform Admins can also reach the platform policy that requires 2FA (to turn it off). */
    static final String PLATFORM_SETTINGS = "/api/platform/settings/**";

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    private final OrgFeatureAccessService orgAccess;
    private final PlatformSettingsService platformSettingsService;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof UserDetailsImpl ud) || ud.getAppUser() == null) return true;
        AppUser user = ud.getAppUser();
        if (user.getRole() == AppUser.Role.SIGNER) return true;   // signer portal has its own rules
        if (!setupPending(user)) return true;

        String path = request.getServletPath() + (request.getPathInfo() != null ? request.getPathInfo() : "");
        if (allowed(path, user.getRole())) return true;
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                user.isMustChangePassword()
                        ? "Set a new password on your profile before continuing."
                        : "Set up two-factor authentication on your profile before continuing.");
    }

    boolean setupPending(AppUser user) {
        if (user.isMustChangePassword()) return true;
        if (user.isMfaEnabled()) return false;
        var mfa = platformSettingsService.getSettings().getSecurity().getMfa();
        boolean platformRequires = mfa != null && mfa.isRequired();
        return platformRequires || orgAccess.orgRequiresMfa(user.getOrganizationId());
    }

    static boolean allowed(String path, AppUser.Role role) {
        for (String p : ALLOWED) if (MATCHER.match(p, path)) return true;
        return role == AppUser.Role.PLATFORM_ADMIN
                && (MATCHER.match(PLATFORM_SETTINGS, path) || "/api/platform/settings".equals(path));
    }
}
