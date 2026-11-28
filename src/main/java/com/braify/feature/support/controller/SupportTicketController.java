package com.braify.feature.support.controller;

import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicketOccurrence;
import com.braify.feature.support.service.SupportTicketService;
import com.braify.feature.user.model.AppUser;
import com.braify.security.UserDetailsImpl;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Automatic error tickets — Platform Admins only. */
@RestController
@RequestMapping("/api/support-tickets")
@RequiredArgsConstructor
@PreAuthorize("hasRole('PLATFORM_ADMIN')")
@Tag(name = "Support tickets", description = "Unexpected server errors raised automatically (Platform Admin only)")
public class SupportTicketController {

    private final SupportTicketService service;

    @GetMapping
    @Operation(summary = "List support tickets")
    public Page<SupportTicket> list(
            @RequestParam(required = false) List<SupportTicket.Status> status,
            @RequestParam(required = false) String area,
            @RequestParam(required = false) String orgId,
            @RequestParam(required = false) String assigneeId,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to,
            @RequestParam(required = false) String q,
            @RequestParam(required = false) String sort,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return service.list(status, area, orgId, from, to, q, assigneeId, sort, page, size);
    }

    @GetMapping("/summary")
    @Operation(summary = "Ticket counts per status and functional areas")
    public Map<String, Object> summary() {
        return service.summary();
    }

    @GetMapping("/assignees")
    @Operation(summary = "Platform Admins a ticket can be assigned to")
    public List<Map<String, String>> assignees() {
        return service.assignees();
    }

    @GetMapping("/lookup")
    @Operation(summary = "Find the ticket for a reference code (ERR-XXXXXX)")
    public Map<String, Object> lookup(@RequestParam String reference) {
        String id = service.ticketIdForReference(reference);
        if (id == null) throw new RuntimeException("Ticket not found for reference " + reference.trim().toUpperCase());
        Map<String, Object> body = new HashMap<>();
        body.put("ticketId", id);
        return body;
    }

    @GetMapping("/{id}")
    @Operation(summary = "Get a support ticket")
    public SupportTicket get(@PathVariable String id) {
        return service.get(id);
    }

    @GetMapping("/{id}/occurrences")
    @Operation(summary = "Occurrences of a ticket's error (last 90 days)")
    public Page<SupportTicketOccurrence> occurrences(@PathVariable String id,
                                                     @RequestParam(defaultValue = "0") int page,
                                                     @RequestParam(defaultValue = "20") int size) {
        return service.occurrences(id, page, size);
    }

    public record StatusRequest(SupportTicket.Status status) {}

    @PatchMapping("/{id}/status")
    @Operation(summary = "Change a ticket's status")
    public SupportTicket updateStatus(@PathVariable String id, @RequestBody StatusRequest body, Authentication auth) {
        return service.updateStatus(id, body != null ? body.status() : null, me(auth));
    }

    public record AssignRequest(String assigneeId) {}

    @PatchMapping("/{id}/assignee")
    @Operation(summary = "Assign a ticket to a Platform Admin (null to unassign)")
    public SupportTicket assign(@PathVariable String id, @RequestBody AssignRequest body, Authentication auth) {
        return service.assign(id, body != null ? body.assigneeId() : null, me(auth));
    }

    public record NoteRequest(String text) {}

    @PostMapping("/{id}/notes")
    @Operation(summary = "Add an internal note to a ticket")
    public SupportTicket addNote(@PathVariable String id, @RequestBody NoteRequest body, Authentication auth) {
        return service.addNote(id, body != null ? body.text() : null, me(auth));
    }

    private static AppUser me(Authentication auth) {
        return ((UserDetailsImpl) auth.getPrincipal()).getAppUser();
    }
}
