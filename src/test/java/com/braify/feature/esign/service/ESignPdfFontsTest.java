package com.braify.feature.esign.service;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import static org.assertj.core.api.Assertions.assertThat;

class ESignPdfFontsTest {

    @Test
    void plainLatinStaysOnHelvetica() throws Exception {
        try (PDDocument pdf = new PDDocument()) {
            ESignPdfService.Fonts f = new ESignPdfService.Fonts(pdf);
            assertThat(f.pick(PDType1Font.HELVETICA, "Jane Smith")).isSameAs(PDType1Font.HELVETICA);
        }
    }

    /** "ő", Polish, Cyrillic and Greek used to make finalization fail permanently. */
    @Test
    void nonLatinTextIsDrawnAndSurvivesSave() throws Exception {
        String names = "Łukasz Kovács Józsefné Иван Петров Σοφία";
        byte[] saved;
        try (PDDocument pdf = new PDDocument()) {
            PDPage page = new PDPage();
            pdf.addPage(page);
            ESignPdfService.Fonts f = new ESignPdfService.Fonts(pdf);
            PDFont font = f.pick(PDType1Font.HELVETICA, names);
            assertThat(font).isInstanceOf(PDType0Font.class);
            try (PDPageContentStream cs = new PDPageContentStream(pdf, page)) {
                cs.beginText();
                cs.setFont(font, 12);
                cs.newLineAtOffset(50, 700);
                cs.showText(f.clean(font, names));
                cs.endText();
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            pdf.save(out);
            saved = out.toByteArray();
        }
        try (PDDocument back = PDDocument.load(new ByteArrayInputStream(saved))) {
            assertThat(new PDFTextStripper().getText(back)).contains("Łukasz", "Иван", "Σοφία");
        }
    }

    @Test
    void charactersNoFontHasBecomeQuestionMarksInsteadOfFailing() throws Exception {
        try (PDDocument pdf = new PDDocument()) {
            ESignPdfService.Fonts f = new ESignPdfService.Fonts(pdf);
            PDFont font = f.pick(PDType1Font.HELVETICA, "山田 太郎");
            assertThat(f.clean(font, "山田 Taro")).isEqualTo("?? Taro");
        }
    }
}
