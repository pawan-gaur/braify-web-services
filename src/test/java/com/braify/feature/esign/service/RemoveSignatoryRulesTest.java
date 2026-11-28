package com.braify.feature.esign.service;

import com.braify.feature.esign.model.ESignDocument;
import com.braify.feature.esign.model.ESignDocument.SignatoryStatus;
import com.braify.feature.esign.model.ESignSignatureField;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RemoveSignatoryRulesTest {

    private static ESignDocument.Signatory sig(String id, int order, SignatoryStatus st) {
        return ESignDocument.Signatory.builder().id(id).name(id).email(id + "@x.com").signingOrder(order).status(st).build();
    }

    @Test
    void cantRemoveTheLastSignerWhenNobodyHasSigned() {
        List<ESignDocument.Signatory> sigs = List.of(sig("a", 1, SignatoryStatus.PENDING), sig("b", 2, SignatoryStatus.REMOVED));
        assertThatThrownBy(() -> ESignDocumentService.assertRemovable(sigs, "a"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("cancel the document");
    }

    @Test
    void canRemoveWhenSomeoneElseStillSignsOrAlreadySigned() {
        assertThatCode(() -> ESignDocumentService.assertRemovable(
                List.of(sig("a", 1, SignatoryStatus.PENDING), sig("b", 2, SignatoryStatus.VIEWED)), "a")).doesNotThrowAnyException();
        assertThatCode(() -> ESignDocumentService.assertRemovable(
                List.of(sig("a", 1, SignatoryStatus.SIGNED), sig("b", 2, SignatoryStatus.PENDING)), "b")).doesNotThrowAnyException();
    }

    @Test
    void turnSkipsSignedAndRemoved() {
        List<ESignDocument.Signatory> sigs = List.of(sig("a", 1, SignatoryStatus.SIGNED),
                sig("b", 2, SignatoryStatus.REMOVED), sig("c", 3, SignatoryStatus.PENDING), sig("d", 4, SignatoryStatus.PENDING));
        assertThat(ESignDocumentService.currentTurnHolder(sigs)).get().extracting(ESignDocument.Signatory::getId).isEqualTo("c");
    }

    @Test
    void removedSignersFieldsAreLeftOffThePdf() {
        ESignDocument doc = new ESignDocument();
        doc.setSignatories(List.of(sig("a", 1, SignatoryStatus.REMOVED), sig("b", 2, SignatoryStatus.SIGNED)));
        ESignSignatureField ofA = ESignSignatureField.builder().id("1").signatoryId("a").filledBy(ESignSignatureField.FilledBy.SIGNER).build();
        ESignSignatureField unassigned = ESignSignatureField.builder().id("2").filledBy(ESignSignatureField.FilledBy.SIGNER).build(); // → first signer (a)
        ESignSignatureField ofB = ESignSignatureField.builder().id("3").signatoryId("b").filledBy(ESignSignatureField.FilledBy.SIGNER).build();
        ESignSignatureField creator = ESignSignatureField.builder().id("4").filledBy(ESignSignatureField.FilledBy.CREATOR).build();
        assertThat(ESignClientService.withoutRemovedSigners(doc, List.of(ofA, unassigned, ofB, creator)))
                .extracting(ESignSignatureField::getId).containsExactly("3", "4");
    }

    @Test
    void awaitingMeansNotSignedAndNotRemoved() {
        assertThat(SignatoryStatus.awaiting(SignatoryStatus.PENDING)).isTrue();
        assertThat(SignatoryStatus.awaiting(SignatoryStatus.VIEWED)).isTrue();
        assertThat(SignatoryStatus.awaiting(null)).isTrue();
        assertThat(SignatoryStatus.awaiting(SignatoryStatus.SIGNED)).isFalse();
        assertThat(SignatoryStatus.awaiting(SignatoryStatus.REMOVED)).isFalse();
    }
}
