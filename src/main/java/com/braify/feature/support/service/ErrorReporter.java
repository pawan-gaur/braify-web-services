package com.braify.feature.support.service;

import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicketOccurrence.ActorType;
import com.braify.feature.user.model.AppUser;
import com.braify.security.ApiKeyPrincipal;
import com.braify.security.SignerPrincipal;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerMapping;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Entry point for automatic support tickets. Call {@link #reportRequest} for an unexpected (5xx)
 * error in a request and {@link #reportJob} for a failed background job.
 *
 * <p>Context (user, org, endpoint, feature) is captured on the calling thread; the database work
 * runs on a small dedicated pool so the user's error response is never slowed down by it, and a
 * failing / unreachable database can't make things worse. Never throws.
 */
@Slf4j
@Component
public class ErrorReporter {

    private final SupportTicketRecorder recorder;
    private final ThreadPoolExecutor executor;

    public ErrorReporter(SupportTicketRecorder recorder) {
        this.recorder = recorder;
        AtomicInteger n = new AtomicInteger();
        this.executor = new ThreadPoolExecutor(1, 2, 60, TimeUnit.SECONDS, new ArrayBlockingQueue<>(500),
                r -> {
                    Thread t = new Thread(r, "support-ticket-" + n.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                },
                (r, ex) -> log.warn("Support ticket queue full — an error occurrence was not recorded"));
    }

    @PreDestroy
    void shutdown() {
        executor.shutdown();
        try { executor.awaitTermination(5, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    // ── Requests ─────────────────────────────────────────────────────────────

    /**
     * Records an unexpected error of the current HTTP request.
     * @return the reference code to show the user, or null if nothing is recorded (client disconnect)
     */
    public String reportRequest(Throwable error, int httpStatus) {
        try {
            if (error == null || ErrorDetails.isClientDisconnect(error)) return null;
            ErrorEvent event = captureRequest(error, httpStatus);
            submit(event);
            return event.reference();
        } catch (Exception e) {
            log.warn("Could not report error to support tickets: {}", e.getMessage());
            return null;
        }
    }

    ErrorEvent captureRequest(Throwable error, int httpStatus) {
        HttpServletRequest req = currentRequest();
        String method = null, endpoint = null, area = null, action = null, signingToken = null, viewToken = null;
        String pathOrgId = null;
        if (req != null) {
            method = req.getMethod();
            Object pattern = req.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
            endpoint = pattern != null ? pattern.toString() : ErrorDetails.normalizePath(req.getRequestURI());
            Object handler = req.getAttribute(HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
            if (handler instanceof HandlerMethod hm) {
                area = areaOf(hm.getBeanType());
                action = actionOf(hm);
            }
            Object vars = req.getAttribute(HandlerMapping.URI_TEMPLATE_VARIABLES_ATTRIBUTE);
            if (vars instanceof Map<?, ?> m) {
                Object token = m.get("token");
                if (token != null && endpoint != null) {
                    if (endpoint.startsWith("/api/esign/sign/")) signingToken = token.toString();
                    else if (endpoint.startsWith("/api/esign/view/")) viewToken = token.toString();
                }
                Object org = m.get("orgId");
                if (org != null) pathOrgId = org.toString();
            }
        }
        if (area == null) area = "Platform";
        if (action == null) action = method != null && endpoint != null ? method + " " + endpoint : "Request";

        ActorType actor = ActorType.ANONYMOUS;
        String userId = null, email = null, name = null, role = null, orgId = null, apiKeyId = null, apiKeyPrefix = null;
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Object principal = auth != null ? auth.getPrincipal() : null;
        if (principal instanceof UserDetailsImpl ud) {
            AppUser u = ud.getAppUser();
            actor = ActorType.USER;
            userId = u.getId();
            email = u.getEmail();
            name = u.getFullName();
            role = u.getRole() != null ? u.getRole().name() : null;
            orgId = u.getOrganizationId();
        } else if (principal instanceof ApiKeyPrincipal ak) {
            actor = ActorType.API_KEY;
            orgId = ak.orgId();
            apiKeyId = ak.apiKeyId();
            apiKeyPrefix = ak.keyPrefix();
        } else if (principal instanceof SignerPrincipal sp) {
            actor = ActorType.SIGNER;
            userId = sp.accountId();
            email = sp.email();
        } else if (signingToken != null || viewToken != null) {
            actor = ActorType.SIGNER;   // identified from the link by the recorder
        }
        // A Platform Admin working inside an organisation: attribute the error to that org.
        if (orgId == null && pathOrgId != null) orgId = pathOrgId;

        return new ErrorEvent(ErrorDetails.newReference(), LocalDateTime.now(), SupportTicket.Kind.REQUEST, error,
                method, endpoint, httpStatus, area, action, null,
                actor, userId, email, name, role, orgId, apiKeyId, apiKeyPrefix, signingToken, viewToken);
    }

    private static HttpServletRequest currentRequest() {
        try {
            if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes sra) return sra.getRequest();
        } catch (Exception ignored) { /* no request bound */ }
        return null;
    }

    /** Controller's OpenAPI tag ("E-Sign — Creator"), else a readable form of its class name. */
    static String areaOf(Class<?> beanType) {
        Class<?> c = org.springframework.util.ClassUtils.getUserClass(beanType);
        Tag tag = c.getAnnotation(Tag.class);
        if (tag != null && !tag.name().isBlank()) return tag.name().trim();
        String simple = c.getSimpleName().replaceAll("Controller$", "");
        return switch (simple) {
            case "Auth" -> "Sign-in & accounts";
            case "User" -> "Users";
            case "AuditLog" -> "Audit log";
            case "OnboardingRequest" -> "Onboarding";
            case "Session" -> "Sessions";
            case "Tracking" -> "Email tracking";
            default -> ErrorDetails.humanize(simple);
        };
    }

    /** Endpoint's OpenAPI summary ("Send document"), else its method name made readable. */
    static String actionOf(HandlerMethod hm) {
        Operation op = hm.getMethodAnnotation(Operation.class);
        if (op != null && !op.summary().isBlank()) return op.summary().trim();
        return ErrorDetails.humanize(hm.getMethod().getName());
    }

    // ── Background jobs ──────────────────────────────────────────────────────

    /** Records a background-job failure (actor "System"). */
    public void reportJob(String jobName, Throwable error) {
        reportJob(jobName, error, null);
    }

    /** Records a background-job failure that belongs to an organisation (e.g. one bulk campaign). */
    public void reportJob(String jobName, Throwable error, String orgId) {
        try {
            if (error == null) return;
            submit(new ErrorEvent(ErrorDetails.newReference(), LocalDateTime.now(), SupportTicket.Kind.JOB, error,
                    null, null, null, "Background job", jobName, jobName,
                    ActorType.SYSTEM, null, null, null, null, orgId, null, null, null, null));
        } catch (Exception e) {
            log.warn("Could not report job failure to support tickets: {}", e.getMessage());
        }
    }

    private void submit(ErrorEvent event) {
        executor.execute(() -> {
            try {
                recorder.record(event);
            } catch (Exception e) {
                log.warn("Recording support ticket {} failed: {}", event.reference(), e.getMessage());
            }
        });
    }
}
