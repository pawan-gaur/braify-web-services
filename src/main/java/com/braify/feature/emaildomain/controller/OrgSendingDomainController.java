package com.braify.feature.emaildomain.controller;

import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.braify.feature.emaildomain.service.OrgSendingDomainService;
import com.braify.feature.user.model.AppUser;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/** Organisation's own sending domain on the platform Resend account (Platform Admin, or the org's Org Admin). */
@RestController
@RequestMapping("/api/organizations/{orgId}/email-domain")
@RequiredArgsConstructor
@PreAuthorize("hasAnyRole('PLATFORM_ADMIN','ORG_ADMIN')")
@Tag(name = "Email sending domain", description = "Send the organisation's emails from its own domain through the platform's Resend account")
public class OrgSendingDomainController {

    private final OrgSendingDomainService service;

    @GetMapping
    @Operation(summary = "The organisation's sending domain, its DNS records and whether it is in use")
    public Map<String, Object> get(@PathVariable String orgId, Authentication auth) {
        return service.view(orgId, me(auth));
    }

    @PostMapping
    @Operation(summary = "Add a sending domain (returns the DNS records to publish)")
    public OrgSendingDomain add(@PathVariable String orgId, @RequestBody OrgSendingDomainService.AddRequest body, Authentication auth) {
        return service.add(orgId, body, me(auth));
    }

    @PutMapping
    @Operation(summary = "Change the sender address / name / reply-to, or turn the domain on or off")
    public OrgSendingDomain update(@PathVariable String orgId, @RequestBody OrgSendingDomainService.SenderRequest body, Authentication auth) {
        return service.updateSender(orgId, body, me(auth));
    }

    @PostMapping("/verify")
    @Operation(summary = "Ask Resend to check the DNS records now")
    public OrgSendingDomain verify(@PathVariable String orgId, Authentication auth) {
        return service.verify(orgId, me(auth));
    }

    @PostMapping("/refresh")
    @Operation(summary = "Read the latest status from Resend")
    public OrgSendingDomain refresh(@PathVariable String orgId, Authentication auth) {
        return service.refresh(orgId, me(auth));
    }

    public record TestRequest(String testRecipient) {}

    @PostMapping("/test")
    @Operation(summary = "Send a test email from the domain")
    public Map<String, Object> test(@PathVariable String orgId, @RequestBody TestRequest body, Authentication auth) {
        return service.sendTest(orgId, body != null ? body.testRecipient() : null, me(auth));
    }

    @DeleteMapping
    @Operation(summary = "Remove the domain (emails go back to the Braify sender)")
    public ResponseEntity<Void> remove(@PathVariable String orgId, Authentication auth) {
        service.remove(orgId, me(auth));
        return ResponseEntity.noContent().build();
    }

    private static AppUser me(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }
}
