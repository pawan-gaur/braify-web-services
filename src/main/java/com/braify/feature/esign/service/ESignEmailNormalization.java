package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.signer.service.SignerEmails;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.mapping.event.BeforeConvertCallback;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Keeps every email on an e-sign document normalized (trimmed, ASCII lower-case — {@link SignerEmails#normalize}),
 * so the signer inbox can match with exact, index-backed equality instead of case-insensitive regexes.
 *
 * <ul>
 *   <li>New writes: a {@link BeforeConvertCallback} normalizes the document on every save.</li>
 *   <li>Existing data: a one-time background pass rewrites only the email fields (targeted {@code $set},
 *       so concurrent signing updates survive), then records a marker in {@code app_migrations}.
 *       Until the marker exists the inbox keeps using the regex match.</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ESignEmailNormalization implements BeforeConvertCallback<ESignDocument> {

    static final String MARKER_ID = "esign-email-normalize-v1";
    private static final String MARKERS = "app_migrations";
    /** Any upper-case ASCII letter or surrounding whitespace means "not normalized yet". */
    private static final Pattern DIRTY = Pattern.compile("[A-Z]|^\\s|\\s$");

    private final MongoTemplate mongoTemplate;
    private volatile boolean migrated;

    /** True once every stored document has normalized emails (exact matching is then safe). */
    public boolean migrated() {
        if (!migrated) migrated = mongoTemplate.exists(Query.query(Criteria.where("_id").is(MARKER_ID)), MARKERS);
        return migrated;
    }

    @Override
    public ESignDocument onBeforeConvert(ESignDocument doc, String collection) {
        doc.setClientEmail(SignerEmails.normalize(doc.getClientEmail()));
        doc.setCcEmails(normalizeAll(doc.getCcEmails()));
        doc.setCompletionCcEmails(normalizeAll(doc.getCompletionCcEmails()));
        if (doc.getSignatories() != null) {
            for (ESignDocument.Signatory s : doc.getSignatories()) s.setEmail(SignerEmails.normalize(s.getEmail()));
        }
        return doc;
    }

    private static List<String> normalizeAll(List<String> emails) {
        if (emails == null) return null;
        List<String> out = new ArrayList<>(emails.size());
        for (String e : emails) {
            String n = SignerEmails.normalize(e);
            if (n != null && !out.contains(n)) out.add(n);
        }
        return out;
    }

    /** One-time pass over existing documents (background; safe to re-run). */
    @Async
    @EventListener(ApplicationReadyEvent.class)
    public void migrateExisting() {
        if (migrated()) return;
        Query dirty = new Query(new Criteria().orOperator(
                Criteria.where("clientEmail").regex(DIRTY),
                Criteria.where("ccEmails").regex(DIRTY),
                Criteria.where("completionCcEmails").regex(DIRTY),
                Criteria.where("signatories.email").regex(DIRTY)));
        dirty.fields().include("clientEmail", "ccEmails", "completionCcEmails", "signatories.email");
        int fixed = 0, failed = 0;
        for (Document d : mongoTemplate.find(dirty, Document.class, "esign_documents")) {
            try {
                Update u = new Update();
                String client = d.getString("clientEmail");
                if (client != null) u.set("clientEmail", SignerEmails.normalize(client));
                setList(u, "ccEmails", d.getList("ccEmails", String.class));
                setList(u, "completionCcEmails", d.getList("completionCcEmails", String.class));
                List<Document> sigs = d.getList("signatories", Document.class);
                if (sigs != null) {
                    for (int i = 0; i < sigs.size(); i++) {
                        String e = sigs.get(i).getString("email");
                        String n = SignerEmails.normalize(e);
                        if (e != null && !Objects.equals(e, n)) u.set("signatories." + i + ".email", n);
                    }
                }
                if (!u.getUpdateObject().isEmpty()) {
                    mongoTemplate.updateFirst(Query.query(Criteria.where("_id").is(d.get("_id"))), u, "esign_documents");
                    fixed++;
                }
            } catch (Exception e) {
                failed++;
                log.warn("E-sign email normalization failed for {}: {}", d.get("_id"), e.getMessage());
            }
        }
        if (failed == 0) {
            mongoTemplate.save(new Document("_id", MARKER_ID).append("doneAt", LocalDateTime.now()).append("fixed", fixed), MARKERS);
            migrated = true;
            log.info("E-sign email normalization done: {} document(s) updated", fixed);
        } else {
            log.warn("E-sign email normalization: {} updated, {} failed — will retry on next start", fixed, failed);
        }
    }

    private static void setList(Update u, String field, List<String> values) {
        if (values == null) return;
        List<String> n = normalizeAll(values);
        if (!n.equals(values)) u.set(field, n);
    }
}
