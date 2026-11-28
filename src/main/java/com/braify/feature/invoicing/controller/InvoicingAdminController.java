package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.InvoiceSettings;
import com.braify.feature.invoicing.model.OrgBillingProfile;
import com.braify.feature.invoicing.model.RateCard;
import com.braify.feature.invoicing.service.BillingProfileService;
import com.braify.feature.invoicing.service.InvoiceSettingsService;
import com.braify.feature.invoicing.service.RateCardService;
import com.braify.feature.invoicing.service.UsageMeter;
import com.braify.feature.user.model.AppUser;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Manual invoice billing setup — Platform Admin only. */
@RestController
@RequestMapping("/api/invoicing")
@RequiredArgsConstructor
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
@Tag(name = "Invoicing", description = "Price lists, per-organisation billing settings and usage (Platform Admin)")
public class InvoicingAdminController {

    private final RateCardService rateCards;
    private final BillingProfileService profiles;
    private final InvoiceSettingsService settings;
    private final UsageMeter usageMeter;
    private final com.braify.feature.invoicing.service.InvoiceService invoices;
    private final com.braify.feature.invoicing.service.InvoicePdfRenderer pdf;

    @GetMapping("/metrics")
    @Operation(summary = "Billable usage metrics")
    public List<Map<String, Object>> metrics() {
        return Arrays.stream(BillingMetric.values()).map(m -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("key", m.name());
            o.put("label", m.label);
            o.put("unit", m.unit);
            o.put("description", m.description);
            o.put("peak", m.isPeak());
            return o;
        }).toList();
    }

    // ── Default price lists ──────────────────────────────────────────────────

    @GetMapping("/rate-cards")
    @Operation(summary = "List default price lists (per plan and currency)")
    public List<RateCard> listDefaults() {
        return rateCards.listDefaults();
    }

    @PostMapping("/rate-cards")
    @Operation(summary = "Create a default price list")
    public RateCard createDefault(@RequestBody RateCard body, Authentication auth) {
        return rateCards.createDefault(body, me(auth));
    }

    @PutMapping("/rate-cards/{id}")
    @Operation(summary = "Update a default price list")
    public RateCard updateDefault(@PathVariable String id, @RequestBody RateCard body, Authentication auth) {
        return rateCards.updateDefault(id, body, me(auth));
    }

    @DeleteMapping("/rate-cards/{id}")
    @Operation(summary = "Delete a default price list")
    public ResponseEntity<Void> deleteDefault(@PathVariable String id, Authentication auth) {
        rateCards.deleteDefault(id, me(auth));
        return ResponseEntity.noContent().build();
    }

    // ── Per organisation ─────────────────────────────────────────────────────

    @GetMapping("/orgs")
    @Operation(summary = "Organisations with invoice billing on")
    public List<Map<String, Object>> invoicedOrgs() {
        return profiles.invoiced();
    }

    @GetMapping("/orgs/{orgId}/profile")
    @Operation(summary = "Get an organisation's billing settings")
    public OrgBillingProfile getProfile(@PathVariable String orgId) {
        return profiles.get(orgId);
    }

    @PutMapping("/orgs/{orgId}/profile")
    @Operation(summary = "Update an organisation's billing settings (turn invoice billing on / off)")
    public OrgBillingProfile saveProfile(@PathVariable String orgId, @RequestBody OrgBillingProfile body, Authentication auth) {
        return profiles.saveByPlatformAdmin(orgId, body, me(auth));
    }

    @GetMapping("/orgs/{orgId}/rate-card")
    @Operation(summary = "The organisation's prices: its own, or the plan default in its currency")
    public Map<String, Object> getOrgRateCard(@PathVariable String orgId) {
        OrgBillingProfile p = profiles.get(orgId);
        RateCardService.Effective eff = rateCards.effective(orgId, p.getCurrency());
        Map<String, Object> out = new HashMap<>();
        out.put("source", eff.source());
        out.put("effective", eff.card());
        out.put("currency", p.getCurrency());
        return out;
    }

    @PutMapping("/orgs/{orgId}/rate-card")
    @Operation(summary = "Set the organisation's own prices")
    public RateCard saveOrgRateCard(@PathVariable String orgId, @RequestBody RateCard body, Authentication auth) {
        OrgBillingProfile p = profiles.get(orgId);
        return rateCards.saveOrgCard(orgId, body, p.getCurrency(), me(auth));
    }

    @DeleteMapping("/orgs/{orgId}/rate-card")
    @Operation(summary = "Remove the organisation's own prices (use the plan default again)")
    public ResponseEntity<Void> deleteOrgRateCard(@PathVariable String orgId, Authentication auth) {
        rateCards.deleteOrgCard(orgId, profiles.get(orgId), me(auth));
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/orgs/{orgId}/usage")
    @Operation(summary = "Billable usage for a period (inclusive dates, UTC)")
    public Map<String, Object> usage(@PathVariable String orgId,
                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
                                     @RequestParam @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to) {
        profiles.get(orgId);   // 404 for an unknown org
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("from", from.toString());
        out.put("to", to.toString());
        out.put("metrics", usageMeter.measure(orgId, from, to).stream().map(m -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("metric", m.metric().name());
            o.put("label", m.metric().label);
            o.put("unit", m.metric().unit);
            o.put("quantity", m.quantity());
            o.put("estimated", m.estimated());
            o.put("note", m.note());
            return o;
        }).toList());
        return out;
    }

    // ── Seller details ───────────────────────────────────────────────────────

    @GetMapping("/settings")
    @Operation(summary = "Braify's seller details printed on invoices")
    public InvoiceSettings getSettings() {
        return settings.get();
    }

    @GetMapping("/settings/preview.pdf")
    @Operation(summary = "A sample invoice with the current seller details and design")
    public org.springframework.http.ResponseEntity<byte[]> previewPdf() {
        return org.springframework.http.ResponseEntity.ok()
                .header(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"sample-invoice.pdf\"")
                .contentType(org.springframework.http.MediaType.APPLICATION_PDF)
                .body(pdf.render(invoices.sample()));
    }

    @PutMapping("/settings")
    @Operation(summary = "Update the seller details printed on invoices")
    public InvoiceSettings saveSettings(@RequestBody InvoiceSettings body, Authentication auth) {
        return settings.save(body, me(auth));
    }

    private static AppUser me(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }
}
