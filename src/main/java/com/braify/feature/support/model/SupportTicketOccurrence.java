package com.braify.feature.support.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.springframework.data.annotation.Id;
import org.springframework.data.mongodb.core.index.CompoundIndex;
import org.springframework.data.mongodb.core.index.Indexed;
import org.springframework.data.mongodb.core.mapping.Document;

import java.time.LocalDateTime;

/**
 * A single time a {@link SupportTicket}'s error happened: who, where, when. Never holds request
 * bodies, headers, tokens or file contents. Deleted 90 days after it happened ({@link #expiresAt}).
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@Document(collection = "support_ticket_occurrences")
@CompoundIndex(name = "idx_ticket_occurred", def = "{'ticketId': 1, 'occurredAt': -1}")
public class SupportTicketOccurrence {

    /** Who triggered the request (or SYSTEM for background jobs). */
    public enum ActorType { USER, SIGNER, API_KEY, SYSTEM, ANONYMOUS }

    @Id
    private String id;
    private String ticketId;

    /** Code the user was shown, e.g. ERR-7F3K2Q. */
    @Indexed(unique = true)
    private String reference;
    private LocalDateTime occurredAt;

    private ActorType actorType;
    private String userId;
    private String userEmail;
    private String userName;
    private String role;
    private String orgId;
    private String orgName;
    private String apiKeyId;
    private String apiKeyName;
    private String documentId;
    private String documentTitle;
    private String jobName;

    private String httpMethod;
    private String endpoint;
    private Integer httpStatus;

    private String errorType;
    private String message;

    @Indexed(expireAfterSeconds = 0)
    private LocalDateTime expiresAt;
}
