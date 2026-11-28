package com.braify.feature.pdf.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class PreviewWatermarkTest {

    @Test
    void everyPageIsStampedPreview() throws Exception {
        byte[] src;
        try (PDDocument d = new PDDocument()) {
            d.addPage(new PDPage()); d.addPage(new PDPage());
            ByteArrayOutputStream out = new ByteArrayOutputStream(); d.save(out); src = out.toByteArray();
        }
        byte[] marked = PdfGenerationService.watermark(src, "PREVIEW");
        try (PDDocument d = PDDocument.load(new ByteArrayInputStream(marked))) {
            assertThat(d.getNumberOfPages()).isEqualTo(2);
            PDFTextStripper t = new PDFTextStripper();
            for (int p = 1; p <= 2; p++) {
                t.setStartPage(p); t.setEndPage(p);
                assertThat(t.getText(d).replaceAll("\\s", "")).contains("PREVIEW");   // diagonal text is extracted in pieces
            }
        }
    }
}
