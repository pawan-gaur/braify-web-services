package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignSigningToken;
import com.braify.feature.esign.repository.ESignSigningTokenRepository;
import com.braify.security.JwtUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Date;
import java.util.List;
import java.util.Optional;

@Slf4j
@Service
@RequiredArgsConstructor
public class ESignTokenService {

    private final JwtUtil jwtUtil;
    private final ESignSigningTokenRepository tokenRepo;

    /**
     * Generates a signing JWT for a specific signatory and persists the token record.
     * Revokes any previously active token for that same signatory, and stores the new
     * {@code jti} on the signatory so the document can track it.
     *
     * @return the raw JWT to embed in the signatory's emailed link
     */
    public String issueSigningToken(ESignDocument doc, ESignDocument.Signatory signatory, int validDays) {
        log.info("Issuing signing token for document='{}' signatory='{}' validDays={}",
                doc.getId(), signatory.getEmail(), validDays);

        // Revoke this signatory's previous active token, if any
        tokenRepo.findByDocumentIdAndSignatoryIdAndUsedFalseAndRevokedAtIsNull(doc.getId(), signatory.getId())
                 .ifPresent(t -> {
                     log.debug("Revoking previous active token jti='{}' for document='{}' signatory='{}'",
                             t.getJti(), doc.getId(), signatory.getId());
                     t.setRevokedAt(LocalDateTime.now());
                     tokenRepo.save(t);
                 });

        LocalDateTime expiresAt = LocalDateTime.now().plusDays(validDays);
        Date expiryDate = Date.from(expiresAt.atZone(ZoneId.systemDefault()).toInstant());

        String jti = java.util.UUID.randomUUID().toString();
        String jwt = jwtUtil.generateSigningToken(jti, signatory.getEmail(), doc.getId(), expiryDate);

        ESignSigningToken record = ESignSigningToken.builder()
                .jti(jti)
                .documentId(doc.getId())
                .signatoryId(signatory.getId())
                .clientEmail(signatory.getEmail())
                .createdBy(doc.getCreatedBy())   // userId of the document owner who sent the document
                .issuedAt(LocalDateTime.now())
                .expiresAt(expiresAt)
                .build();
        tokenRepo.save(record);

        signatory.setTokenJti(jti);   // track the active token on the signatory

        log.debug("Signing token issued jti='{}' for document='{}' signatory='{}' expires={}",
                jti, doc.getId(), signatory.getId(), expiresAt);
        return jwt;
    }

    /**
     * Produces a valid signing link for a reminder <em>without</em> invalidating the original
     * invitation email. If the signatory still has an active (unused, un-revoked, un-expired)
     * token, that same token is reused — a fresh JWT string is minted for the <em>existing</em>
     * {@code jti} and deadline, so both the original and the reminder emails keep working.
     * Only when there is no usable token (e.g. it truly expired) is a new one issued, preserving
     * the document's existing deadline rather than extending it.
     */
    public String reissueSigningToken(ESignDocument doc, ESignDocument.Signatory signatory) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime expiresAt = doc.getTokenExpiresAt() != null
                ? doc.getTokenExpiresAt()
                : now.plusDays(7);

        // Reuse the signatory's existing active token when it is still valid — this is the common
        // reminder case and keeps the ORIGINAL invitation link alive alongside the reminder link.
        var active = tokenRepo.findByDocumentIdAndSignatoryIdAndUsedFalseAndRevokedAtIsNull(
                doc.getId(), signatory.getId());
        if (active.isPresent() && active.get().getExpiresAt() != null
                && active.get().getExpiresAt().isAfter(now)) {
            ESignSigningToken t = active.get();
            Date expiryDate = Date.from(t.getExpiresAt().atZone(ZoneId.systemDefault()).toInstant());
            signatory.setTokenJti(t.getJti());
            log.info("Signing token reused for reminder jti='{}' doc='{}' signatory='{}' expires={}",
                    t.getJti(), doc.getId(), signatory.getId(), t.getExpiresAt());
            return jwtUtil.generateSigningToken(t.getJti(), signatory.getEmail(), doc.getId(), expiryDate);
        }

        // No usable token — mint a fresh one against the document's existing deadline.
        String jti = java.util.UUID.randomUUID().toString();
        Date expiryDate = Date.from(expiresAt.atZone(ZoneId.systemDefault()).toInstant());
        String jwt = jwtUtil.generateSigningToken(jti, signatory.getEmail(), doc.getId(), expiryDate);

        tokenRepo.save(ESignSigningToken.builder()
                .jti(jti)
                .documentId(doc.getId())
                .signatoryId(signatory.getId())
                .clientEmail(signatory.getEmail())
                .createdBy(doc.getCreatedBy())
                .issuedAt(now)
                .expiresAt(expiresAt)
                .build());

        signatory.setTokenJti(jti);
        log.info("Signing token re-issued (reminder, fresh) jti='{}' doc='{}' signatory='{}' expires={}",
                jti, doc.getId(), signatory.getId(), expiresAt);
        return jwt;
    }

    /**
     * Validates a signing JWT:
     * 1. Signature / expiry check via JwtUtil
     * 2. Token record exists, not used, not revoked
     */
    public Optional<ESignSigningToken> validateSigningToken(String jwt) {
        try {
            if (!jwtUtil.isValidSigningToken(jwt)) {
                log.warn("Signing token validation failed: invalid or expired JWT");
                return Optional.empty();
            }

            String jti = jwtUtil.extractJti(jwt);
            return tokenRepo.findByJti(jti)
                    .filter(t -> !t.isUsed() && t.getRevokedAt() == null
                                 && t.getExpiresAt().isAfter(LocalDateTime.now()));
        } catch (Exception e) {
            log.warn("Signing token validation exception: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Minimal decoded view of a signing token (valid signature, expiry ignored). */
    public record TokenPeek(String documentId, String email) {}

    /**
     * Decodes a signing token's {@code documentId} and signer email even if it has expired,
     * so a failed open can be classified (expired vs already-signed vs cancelled). Returns
     * empty for a bad signature, wrong token type, or malformed token.
     */
    public Optional<TokenPeek> peekSigningToken(String jwt) {
        try {
            var claims = jwtUtil.parseTokenIgnoringExpiry(jwt);
            if (!"ESIGN".equals(claims.get("type", String.class))) return Optional.empty();
            return Optional.of(new TokenPeek(claims.get("documentId", String.class), claims.getSubject()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * Mints a read-only view token for a document (no DB record — stateless, validated by signature).
     * Used for the view-only links emailed to CC recipients.
     */
    public String issueViewToken(String documentId, int validDays) {
        Date expiry = Date.from(LocalDateTime.now().plusDays(validDays)
                .atZone(ZoneId.systemDefault()).toInstant());
        return jwtUtil.generateViewToken(documentId, expiry);
    }

    /** A valid view link: the document it opens and when it was issued (for revocation). */
    public record ViewToken(String documentId, LocalDateTime issuedAt) {}

    /** Validates a view JWT (signature, type, expiry) — the caller still checks revocation on the document. */
    public Optional<ViewToken> validateViewToken(String jwt) {
        try {
            if (!jwtUtil.isValidViewToken(jwt)) return Optional.empty();
            String documentId = jwtUtil.extractDocumentId(jwt);
            Date iat = jwtUtil.parseToken(jwt).getIssuedAt();
            LocalDateTime issuedAt = iat != null ? LocalDateTime.ofInstant(iat.toInstant(), ZoneId.systemDefault()) : null;
            return documentId != null && !documentId.isBlank()
                    ? Optional.of(new ViewToken(documentId, issuedAt))
                    : Optional.empty();
        } catch (Exception e) {
            log.warn("View token validation exception: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Revokes every still-active signing token of a document (e.g. when it is cancelled). */
    public int revokeAllForDocument(String documentId) {
        LocalDateTime now = LocalDateTime.now();
        List<ESignSigningToken> active = tokenRepo.findAllByDocumentIdAndUsedFalseAndRevokedAtIsNull(documentId);
        active.forEach(t -> {
            t.setRevokedAt(now);
            tokenRepo.save(t);
        });
        if (!active.isEmpty()) log.info("Revoked {} signing token(s) for document='{}'", active.size(), documentId);
        return active.size();
    }

    /** Revokes every still-active signing token of one signatory (removed by the sender). */
    public int revokeForSignatory(String documentId, String signatoryId) {
        if (signatoryId == null) return 0;
        LocalDateTime now = LocalDateTime.now();
        List<ESignSigningToken> active = tokenRepo.findAllByDocumentIdAndUsedFalseAndRevokedAtIsNull(documentId).stream()
                .filter(t -> signatoryId.equals(t.getSignatoryId()))
                .toList();
        active.forEach(t -> { t.setRevokedAt(now); tokenRepo.save(t); });
        if (!active.isEmpty()) log.info("Revoked {} signing token(s) of signatory '{}' on document '{}'", active.size(), signatoryId, documentId);
        return active.size();
    }

    /** Marks the token as used after successful document submission. */
    public void markUsed(String jti) {
        tokenRepo.findByJti(jti).ifPresent(t -> {
            t.setUsed(true);
            t.setUsedAt(LocalDateTime.now());
            tokenRepo.save(t);
            log.info("Signing token jti='{}' marked as used", jti);
        });
    }

    /**
     * Extracts the document ID from a signing JWT <em>without</em> checking whether the
     * token has already been used.  Used exclusively for post-submission attachment uploads
     * where the token was legitimately consumed during {@code submitDocument()} but the
     * JWT itself is still cryptographically valid (not expired, correct type).
     *
     * @return the documentId claim, or {@link Optional#empty()} if the JWT is invalid/expired
     */
    public Optional<String> extractDocumentIdFromToken(String jwt) {
        try {
            if (!jwtUtil.isValidSigningToken(jwt)) return Optional.empty();
            String documentId = jwtUtil.extractDocumentId(jwt);
            return documentId != null && !documentId.isBlank()
                    ? Optional.of(documentId)
                    : Optional.empty();
        } catch (Exception e) {
            log.warn("extractDocumentIdFromToken failed: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Expires all signing tokens whose expiresAt has passed (called by scheduler). */
    public int expireStaleTokens() {
        // Use targeted repository query instead of findAll() to avoid loading every token
        // (including completed/revoked ones) into JVM heap on every scheduled tick.
        LocalDateTime now = LocalDateTime.now();
        List<ESignSigningToken> stale =
                tokenRepo.findByUsedFalseAndRevokedAtIsNullAndExpiresAtBefore(now);
        stale.forEach(t -> {
            t.setRevokedAt(now);
            tokenRepo.save(t);
        });
        if (!stale.isEmpty()) {
            log.info("Expired {} stale signing token(s)", stale.size());
        }
        return stale.size();
    }
}
