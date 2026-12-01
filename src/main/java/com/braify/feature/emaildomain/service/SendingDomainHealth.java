package com.braify.feature.emaildomain.service;

import com.braify.feature.emaildomain.model.OrgSendingDomain;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;

/**
 * Called by the email dispatcher when Resend rejects a send from an organisation's domain (e.g.
 * the DNS records were removed): the domain stops being used at once — sends fall back to the
 * platform address — and the re-check job looks at it again. Depends only on Mongo (no cycles).
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SendingDomainHealth {

    private final MongoTemplate mongo;

    public void markRejected(String orgId, String error) {
        try {
            long n = mongo.updateFirst(Query.query(Criteria.where("orgId").is(orgId).and("status").is(OrgSendingDomain.Status.VERIFIED)),
                    new Update().set("status", OrgSendingDomain.Status.TEMPORARY_FAILURE)
                            .set("lastError", error != null && error.length() > 500 ? error.substring(0, 500) : error)
                            .set("checkUntil", LocalDateTime.now().plusHours(72))
                            .set("updatedAt", LocalDateTime.now()),
                    OrgSendingDomain.class).getModifiedCount();
            if (n > 0) log.warn("Sending domain of org {} rejected by the provider — falling back to the platform sender: {}", orgId, error);
        } catch (Exception e) {
            log.warn("Could not flag the sending domain of org {}: {}", orgId, e.getMessage());
        }
    }

    /** Resend's error for a from-address whose domain isn't (or no longer is) verified on the account. */
    public static boolean isDomainProblem(Throwable t) {
        for (Throwable cur = t; cur != null; cur = cur.getCause() == cur ? null : cur.getCause()) {
            String m = cur.getMessage() == null ? "" : cur.getMessage().toLowerCase();
            if (m.contains("domain") && (m.contains("not verified") || m.contains("verify") || m.contains("not found")
                    || m.contains("does not exist") || m.contains("not allowed"))) return true;
        }
        return false;
    }
}
