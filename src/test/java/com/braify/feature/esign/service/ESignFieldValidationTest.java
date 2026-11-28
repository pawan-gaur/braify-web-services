package com.braify.feature.esign.service;

import com.braify.feature.esign.dto.SignFieldRequest;
import com.braify.feature.esign.model.ESignSignatureField;
import com.braify.feature.esign.model.ESignSignatureField.FieldType;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ESignFieldValidationTest {

    private static ESignSignatureField field(FieldType t) { return ESignSignatureField.builder().fieldType(t).build(); }

    private static SignFieldRequest req(String method, String value) {
        SignFieldRequest r = new SignFieldRequest(); r.setSigningMethod(method); r.setValue(value); return r;
    }

    private static final String PNG = "data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    @Test
    void acceptsWhatTheSigningPageSends() {
        assertThat(ESignClientService.validateFieldValue(field(FieldType.SIGNATURE), req("draw", PNG)))
                .isEqualTo(ESignSignatureField.SigningMethod.DRAW);
        ESignClientService.validateFieldValue(field(FieldType.SIGNATURE), req("TYPE", "José Łukasz"));
        ESignClientService.validateFieldValue(field(FieldType.DATE), req("TYPE", "2026-11-28"));
        ESignClientService.validateFieldValue(field(FieldType.CHECKBOX), req("TYPE", "false"));
        ESignClientService.validateFieldValue(field(FieldType.TEXT), req("TYPE", ""));   // clearing
    }

    @Test
    void missingMethodIsA400NotA500() {
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.TEXT), req(null, "x")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsValuesThatWouldBreakFinalization() {
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.SIGNATURE), req("UPLOAD", "data:image/svg+xml;base64,PHN2Zz4=")))
                .hasMessageContaining("PNG or JPEG");
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.SIGNATURE), req("DRAW", "not-an-image")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.DATE), req("TYPE", "28/11/2026")))
                .hasMessageContaining("date");
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.CHECKBOX), req("TYPE", "yes")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> ESignClientService.validateFieldValue(field(FieldType.TEXT), req("TYPE", "x".repeat(501))))
                .hasMessageContaining("too long");
    }

    @Test
    void requiredCheckboxMustBeTicked() {
        ESignSignatureField cb = field(FieldType.CHECKBOX);
        cb.setValue("false");
        assertThat(ESignClientService.isFilled(cb)).isFalse();   // ticked then unticked used to pass
        cb.setValue("true");
        assertThat(ESignClientService.isFilled(cb)).isTrue();
    }
}
