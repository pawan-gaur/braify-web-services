package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.service.BillingProfileService;
import com.braify.feature.user.model.AppUser;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** An Org Admin's view of their own organisation's invoice billing details. */
@RestController
@RequestMapping("/api/billing-profile")
@RequiredArgsConstructor
@PreAuthorize("hasRole('ORG_ADMIN')")
@Tag(name = "Billing details", description = "Your organisation's invoice billing details (Org Admin)")
public class MyBillingProfileController {

    private final BillingProfileService profiles;

    public record UpdateRequest(OrgBillingProfile.BillTo billTo, List<String> billingEmails) {}

    @GetMapping
    @Operation(summary = "Get your organisation's billing details")
    public Map<String, Object> get(Authentication auth) {
        return view(profiles.get(orgOf(auth)));
    }

    @PutMapping
    @Operation(summary = "Update your organisation's bill-to details and billing emails")
    public Map<String, Object> update(@RequestBody UpdateRequest body, Authentication auth) {
        AppUser me = me(auth);
        return view(profiles.saveByOrgAdmin(orgOf(auth),
                body != null ? body.billTo() : null, body != null ? body.billingEmails() : null, me));
    }

    /** What an Org Admin may see: no prices or internal notes. */
    private static Map<String, Object> view(OrgBillingProfile p) {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("invoiceBilling", p.isInvoiceBilling());
        o.put("currency", p.getCurrency());
        o.put("paymentTermsDays", p.getPaymentTermsDays());
        o.put("billTo", p.getBillTo());
        o.put("billingEmails", p.getBillingEmails());
        return o;
    }

    private static AppUser me(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }

    private static String orgOf(Authentication auth) {
        String orgId = me(auth).getOrganizationId();
        if (orgId == null) throw new org.springframework.security.access.AccessDeniedException("No organisation");
        return orgId;
    }
}
