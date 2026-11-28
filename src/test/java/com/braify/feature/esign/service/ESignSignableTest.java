package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignSignatureField;
import com.braify.feature.esign.model.ESignSignatureField.FieldType;
import com.braify.feature.esign.model.ESignSignatureField.FilledBy;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ESignSignableTest {

    private static ESignDocument doc(String... signatoryIds) {
        ESignDocument d = new ESignDocument();
        d.setSignatories(java.util.Arrays.stream(signatoryIds)
                .map(id -> ESignDocument.Signatory.builder().id(id).name("Signer " + id).email(id + "@example.com").build())
                .toList());
        return d;
    }

    private static ESignSignatureField field(FieldType type, String signatoryId, FilledBy by) {
        return ESignSignatureField.builder().fieldType(type).signatoryId(signatoryId).filledBy(by).build();
    }

    @Test
    void noFieldsIsRejected() {   // the bulk bug: rows went out with no fields at all
        assertThatThrownBy(() -> ESignDocumentService.assertSignable(doc("s1"), List.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Signature field");
    }

    @Test
    void creatorFilledSignatureDoesNotCount() {
        assertThatThrownBy(() -> ESignDocumentService.assertSignable(doc("s1"),
                List.of(field(FieldType.SIGNATURE, null, FilledBy.CREATOR), field(FieldType.DATE, null, FilledBy.SIGNER))))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unassignedFieldsBelongToTheFirstSigner() {
        assertThatCode(() -> ESignDocumentService.assertSignable(doc("s1"),
                List.of(field(FieldType.SIGNATURE, null, FilledBy.SIGNER)))).doesNotThrowAnyException();
    }

    @Test
    void everySignerNeedsAField() {
        assertThatThrownBy(() -> ESignDocumentService.assertSignable(doc("s1", "s2"),
                List.of(field(FieldType.SIGNATURE, "s1", FilledBy.SIGNER))))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Signer s2");
        assertThatCode(() -> ESignDocumentService.assertSignable(doc("s1", "s2"),
                List.of(field(FieldType.SIGNATURE, "s1", FilledBy.SIGNER), field(FieldType.INITIALS, "s2", FilledBy.SIGNER))))
                .doesNotThrowAnyException();
    }
}
