package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.signer.service.SignerEmails;
import org.springframework.data.mongodb.core.mapping.event.BeforeConvertCallback;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Normalizes every email on an e-sign document before it is saved (trimmed, ASCII lower-case —
 * {@link SignerEmails#normalize}). Existing data is handled by {@link ESignEmailNormalization}.
 *
 * <p>Must stay dependency-free: entity callbacks are loaded while {@code MappingMongoConverter}
 * is being built, so injecting {@code MongoTemplate} (or anything that needs it) here creates a
 * bean cycle at startup.
 */
@Component
public class ESignEmailNormalizingCallback implements BeforeConvertCallback<ESignDocument> {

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

    /** Normalizes and de-duplicates, dropping blanks; null stays null. */
    static List<String> normalizeAll(List<String> emails) {
        if (emails == null) return null;
        List<String> out = new ArrayList<>(emails.size());
        for (String e : emails) {
            String n = SignerEmails.normalize(e);
            if (n != null && !out.contains(n)) out.add(n);
        }
        return out;
    }
}
