package com.braify.security;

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
import java.util.Set;

import static com.braify.shared.Feature.*;

/**
 * Enforces org feature flags and per-feature role access for signed-in (JWT) users — the same
 * rules the UI applies with {@code hasFeature}. API keys are checked in {@link ApiKeyAuthFilter};
 * signer-portal sessions never reach these paths.
 *
 * <p>Rules are matched top to bottom; the first match decides. A rule allows the request when the
 * user may use ANY of its features. Some reads are shared on purpose: e-sign and bulk email pick
 * PDF / email templates and render PDFs from them, so those reads accept either feature.
 */
@Component
@RequiredArgsConstructor
public class FeatureAccessInterceptor implements HandlerInterceptor {

    private static final String PDF   = PDF_TEMPLATES.getKey();
    private static final String EMAIL = EMAIL_TEMPLATES.getKey();
    private static final String ESIGN = E_SIGN.getKey();
    private static final String FILES = FILE_STORAGE.getKey();

    /** method: null = any, "READ" = GET/HEAD, otherwise the exact HTTP method. */
    record Rule(String method, String pattern, Set<String> anyOf) {}

    static final List<Rule> RULES = List.of(
            // PDF templates: listing / reading / rendering is shared with e-sign and bulk email
            new Rule("READ", "/api/templates",            Set.of(PDF, ESIGN, EMAIL)),
            new Rule("READ", "/api/templates/{id}",       Set.of(PDF, ESIGN, EMAIL)),
            new Rule("POST", "/api/generate-pdf",         Set.of(PDF, ESIGN, EMAIL)),
            new Rule("POST", "/api/preview-pdf",          Set.of(PDF, ESIGN, EMAIL)),
            new Rule(null,   "/api/templates/**",         Set.of(PDF)),
            new Rule(null,   "/api/pdf/**",               Set.of(PDF)),
            // Email templates: e-sign picks custom invitation templates
            new Rule("READ", "/api/email-templates",      Set.of(EMAIL, ESIGN)),
            new Rule("READ", "/api/email-templates/{id}", Set.of(EMAIL, ESIGN)),
            new Rule(null,   "/api/email-templates/**",   Set.of(EMAIL)),
            new Rule(null,   "/api/bulk-email/**",        Set.of(EMAIL)),
            // E-sign (the public /sign, /view, /verify links are not gated)
            new Rule("READ", "/api/esign/contacts",       Set.of(ESIGN, EMAIL)),
            new Rule(null,   "/api/esign/documents/**",   Set.of(ESIGN)),
            new Rule(null,   "/api/esign/batches/**",     Set.of(ESIGN)),
            new Rule(null,   "/api/esign/contacts/**",    Set.of(ESIGN)),
            new Rule(null,   "/api/esign/templates/**",   Set.of(ESIGN)),
            new Rule(null,   "/api/organizations/*/esign-reminder-policy/**", Set.of(ESIGN)),
            // File storage
            new Rule(null,   "/api/organizations/*/files/**", Set.of(FILES))
    );

    private static final AntPathMatcher MATCHER = new AntPathMatcher();

    private final OrgFeatureAccessService access;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof UserDetailsImpl user)) return true; // public / API key / signer
        String path = request.getServletPath() + (request.getPathInfo() != null ? request.getPathInfo() : "");
        Rule rule = match(request.getMethod(), path);
        if (rule == null) return true;
        String role = user.getAppUser().getRole().name();
        if (access.canUseAny(user.getAppUser().getOrganizationId(), role, rule.anyOf())) return true;
        throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                "This feature isn't enabled for your organisation or your role.");
    }

    static Rule match(String method, String path) {
        for (Rule r : RULES) {
            if (r.method() != null) {
                boolean ok = "READ".equals(r.method())
                        ? "GET".equals(method) || "HEAD".equals(method)
                        : r.method().equals(method);
                if (!ok) continue;
            }
            if (MATCHER.match(r.pattern(), path)) return r;
        }
        return null;
    }
}
