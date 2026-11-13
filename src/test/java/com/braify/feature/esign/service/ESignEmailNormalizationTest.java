package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class ESignEmailNormalizationTest {

    @Test
    void everyEmailOnTheDocumentIsNormalizedBeforeSave() {
        ESignDocument doc = ESignDocument.builder()
                .clientEmail(" Client@Example.com ")
                .ccEmails(new ArrayList<>(List.of("CC@x.com", "cc@x.com", " Other@X.com")))
                .completionCcEmails(new ArrayList<>(List.of("Done@X.com")))
                .signatories(new ArrayList<>(List.of(ESignDocument.Signatory.builder().email("Jane@Example.COM").build())))
                .build();
        new ESignEmailNormalization(mock(MongoTemplate.class)).onBeforeConvert(doc, "esign_documents");
        assertThat(doc.getClientEmail()).isEqualTo("client@example.com");
        assertThat(doc.getCcEmails()).containsExactly("cc@x.com", "other@x.com");   // de-duplicated
        assertThat(doc.getCompletionCcEmails()).containsExactly("done@x.com");
        assertThat(doc.getSignatories().get(0).getEmail()).isEqualTo("jane@example.com");
    }
}
