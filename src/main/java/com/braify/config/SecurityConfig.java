package com.braify.config;

import com.braify.security.ApiKeyAuthFilter;
import com.braify.security.JwtAuthFilter;
import com.braify.security.RestAuthenticationEntryPoint;
import com.braify.security.UserDetailsServiceImpl;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.core.Authentication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.config.annotation.authentication.configuration.AuthenticationConfiguration;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.config.Customizer;

@Configuration
@EnableWebSecurity
@EnableMethodSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtAuthFilter    jwtAuthFilter;
    private final ApiKeyAuthFilter apiKeyAuthFilter;
    private final UserDetailsServiceImpl userDetailsService;
    private final RestAuthenticationEntryPoint restAuthenticationEntryPoint;

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
        http
            .csrf(AbstractHttpConfigurer::disable)
            .cors(Customizer.withDefaults())
            .sessionManagement(s -> s.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .authorizeHttpRequests(auth -> auth
                // MFA management requires an authenticated session (more specific rule first).
                // Note: /api/auth/login/mfa is NOT matched here — it stays public (the login challenge).
                .requestMatchers("/api/auth/mfa/**").authenticated()
                // /me needs a valid session. It MUST be gated here (not permitAll) so an expired
                // token yields 401 — which the frontend answers with a silent refresh + retry.
                // Left under permitAll, a null Authentication reaches the controller and NPEs (500),
                // and 500 does not trigger the refresh flow → the user is wrongly logged out.
                .requestMatchers("/api/auth/me").authenticated()
                .requestMatchers("/api/auth/**").permitAll()
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/health").permitAll() // public liveness probe (frontend connectivity banner)
                .requestMatchers(org.springframework.http.HttpMethod.HEAD, "/api/health").permitAll() // uptime monitors probe with HEAD
                .requestMatchers("/api/esign/sign/**").permitAll()   // client signing (ESIGN token)
                .requestMatchers("/api/esign/view/**").permitAll()   // read-only CC viewer (ESIGN_VIEW token)
                .requestMatchers("/api/esign/verify/**").permitAll() // public verification
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/s/*").permitAll()   // SMS short links (code → app path)
                .requestMatchers("/api/track/**").permitAll()        // bulk-email open/click/unsubscribe (mail-client hits)
                .requestMatchers(org.springframework.http.HttpMethod.GET, "/api/public/**").permitAll() // public assets (org logo for emails)
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/onboarding").permitAll() // public get-started form
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/public/sms/inbound").permitAll() // SMS STOP/START (shared key)
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/public/analytics/visit").permitAll() // website page-view beacon (traffic report)
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/billing/webhook").permitAll() // Stripe (signature-verified)
                .requestMatchers(org.springframework.http.HttpMethod.POST, "/api/invoice-payments/razorpay/webhook").permitAll() // Razorpay (signature-verified)
                // OpenAPI / Swagger UI — allow unauthenticated access so the frontend doc page can load the spec
                .requestMatchers("/v3/api-docs/**", "/swagger-ui/**", "/swagger-ui.html").permitAll()
                // Signer inbox: signer-portal sessions and Braify users (scoped to their own email).
                .requestMatchers("/api/signer/**").authenticated()
                // External API: organisation API keys (controllers also accept user sessions).
                .requestMatchers("/api/external/**").authenticated()
                // Everything else: authenticated, and NEVER a signer-portal identity or an API key.
                // The filters already scope those to /api/signer/** and /api/external/**; this is the second lock.
                .anyRequest().access((authentication, context) -> {
                    Authentication a = authentication.get();
                    boolean ok = a != null && a.isAuthenticated()
                            && !(a instanceof AnonymousAuthenticationToken)
                            && a.getAuthorities().stream().noneMatch(g ->
                                    "ROLE_SIGNER".equals(g.getAuthority()) || "ROLE_API_KEY".equals(g.getAuthority()));
                    return new AuthorizationDecision(ok);
                })
            )
            // Unauthenticated requests (missing / expired / invalid token) must return
            // 401 — NOT the Spring default of 403 — so the client can distinguish a
            // dead session from a genuine access-denied (403) and redirect to /login.
            .exceptionHandling(ex -> ex.authenticationEntryPoint(restAuthenticationEntryPoint))
            // Register JwtAuthFilter first so its class is recorded in Spring Security's
            // internal filter-order map.  Then ApiKeyAuthFilter is inserted before it —
            // referencing a class that is now known to the order registry.
            .addFilterBefore(jwtAuthFilter, UsernamePasswordAuthenticationFilter.class)
            .addFilterBefore(apiKeyAuthFilter, JwtAuthFilter.class);
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }

    @Bean
    public AuthenticationManager authManager(AuthenticationConfiguration config) throws Exception {
        return config.getAuthenticationManager();
    }
}
