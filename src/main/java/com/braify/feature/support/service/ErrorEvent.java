package com.braify.feature.support.service;

import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicketOccurrence.ActorType;

import java.time.LocalDateTime;

/**
 * Everything captured about one error on the thread where it happened (request / security
 * context are gone by the time the recorder runs). Signing tokens are carried only in memory so
 * the recorder can identify the signer; they are never stored.
 */
public record ErrorEvent(
        String reference,
        LocalDateTime occurredAt,
        SupportTicket.Kind kind,
        Throwable error,
        // where
        String httpMethod,
        String endpoint,
        Integer httpStatus,
        String area,
        String action,
        String jobName,
        // who
        ActorType actorType,
        String userId,
        String userEmail,
        String userName,
        String role,
        String orgId,
        String apiKeyId,
        String apiKeyPrefix,
        String signingToken,
        String viewToken
) {
    public String feature() {
        if (area == null) return action;
        if (action == null) return area;
        return area + " › " + action;
    }
}
