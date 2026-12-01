package com.braify.feature.emaildomain.service;

import com.braify.feature.emaildomain.model.OrgSendingDomain;
import com.resend.Resend;
import com.resend.core.exception.ResendException;
import com.resend.services.domains.model.AbstractDomain;
import com.resend.services.domains.model.CreateDomainOptions;
import com.resend.services.domains.model.CreateDomainResponse;
import com.resend.services.domains.model.Domain;
import com.resend.services.domains.model.Record;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Thin wrapper around the Resend Domains API (create, get, verify, remove). Needs a Resend key with
 * full access — a sending-only key can't manage domains. Errors come back as IllegalStateException
 * with Resend's message.
 */
@Slf4j
@Component
public class ResendDomainApi {

    public record DomainInfo(String id, String status, List<OrgSendingDomain.DnsRecord> records) {}

    public DomainInfo create(String apiKey, String domain, String region) {
        try {
            CreateDomainOptions.Builder b = CreateDomainOptions.builder().name(domain);
            if (region != null) b.region(region);
            CreateDomainResponse r = new Resend(apiKey).domains().create(b.build());
            return info(r, r.getRecords());
        } catch (ResendException e) {
            throw failure("add the domain", e);
        }
    }

    public DomainInfo get(String apiKey, String id) {
        try {
            Domain d = new Resend(apiKey).domains().get(id);
            return info(d, d.getRecords());
        } catch (ResendException e) {
            throw failure("read the domain", e);
        }
    }

    public void verify(String apiKey, String id) {
        try {
            new Resend(apiKey).domains().verify(id);
        } catch (ResendException e) {
            throw failure("start verification", e);
        }
    }

    public void remove(String apiKey, String id) {
        try {
            new Resend(apiKey).domains().remove(id);
        } catch (ResendException e) {
            String m = String.valueOf(e.getMessage()).toLowerCase();
            if (m.contains("not found") || m.contains("404")) return;   // already gone
            throw failure("remove the domain", e);
        }
    }

    private static DomainInfo info(AbstractDomain d, List<Record> records) {
        return new DomainInfo(d.getId(), d.getStatus(), records == null ? List.of() : records.stream()
                .map(r -> OrgSendingDomain.DnsRecord.builder()
                        .record(r.getRecord()).type(r.getType()).name(r.getName()).value(r.getValue())
                        .ttl(r.getTtl()).priority(r.getPriority() > 0 ? r.getPriority() : null).status(r.getStatus())
                        .build())
                .toList());
    }

    private static IllegalStateException failure(String what, ResendException e) {
        log.warn("Resend could not {}: {}", what, e.getMessage());
        String m = e.getMessage() != null ? e.getMessage() : "unknown error";
        if (m.toLowerCase().contains("restricted") || m.toLowerCase().contains("permission")) {
            m += " — the Resend API key needs full access to manage domains (set RESEND_ADMIN_API_KEY).";
        }
        return new IllegalStateException("Resend couldn't " + what + ": " + m, e);
    }
}
