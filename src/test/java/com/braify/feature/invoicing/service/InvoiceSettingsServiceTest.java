package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.InvoiceSettings;
import com.braify.feature.storage.model.StoragePurpose;
import com.braify.feature.storage.model.StoredFile;
import com.braify.feature.storage.service.StorageService;
import com.braify.feature.user.model.AppUser;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.MongoTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class InvoiceSettingsServiceTest {

    @Test void notesAreSplitIntoBulletsWithoutLeadingMarkers() {
        assertThat(InvoiceSettingsService.noteLines(" • Pay by the due date\n\n- Late fee $200 \r\n* Thanks")).containsExactly(
                "Pay by the due date", "Late fee $200", "Thanks");
        assertThat(InvoiceSettingsService.noteLines(null)).isEmpty();
    }

    @Test void colourMustBeHex() {
        assertThat(InvoiceSettingsService.color(" #4f46e5 ")).isEqualTo("#4F46E5");
        assertThat(InvoiceSettingsService.color("")).isNull();
        assertThatThrownBy(() -> InvoiceSettingsService.color("red")).hasMessageContaining("#4F46E5");
        assertThat(InvoicePdfRenderer.color("javascript:x")).isEqualTo(InvoicePdfRenderer.DEFAULT_COLOR);   // never injected into CSS
    }

    @Test void logoMustBeAPrintableImageTheAdminUploaded() {
        MongoTemplate mongo = mock(MongoTemplate.class);
        StorageService storage = mock(StorageService.class);
        when(mongo.save(any(InvoiceSettings.class))).thenAnswer(i -> i.getArgument(0));
        InvoiceSettingsService svc = new InvoiceSettingsService(mongo, storage);
        AppUser pa = AppUser.builder().id("pa").email("pa@x.com").role(AppUser.Role.PLATFORM_ADMIN).build();

        StoredFile svg = new StoredFile(); svg.setId("f1"); svg.setContentType("image/svg+xml");
        when(storage.getForUser("f1", StoragePurpose.BRANDING_LOGO, pa)).thenReturn(svg);
        assertThatThrownBy(() -> svc.save(InvoiceSettings.builder().logoFileId("f1").build(), pa)).hasMessageContaining("PNG or JPEG");

        StoredFile png = new StoredFile(); png.setId("f2"); png.setContentType("image/png");
        when(storage.getForUser("f2", StoragePurpose.BRANDING_LOGO, pa)).thenReturn(png);
        assertThat(svc.save(InvoiceSettings.builder().logoFileId("f2").invoiceNotes("a\nb").build(), pa).getLogoFileId()).isEqualTo("f2");

        String nine = "1\n2\n3\n4\n5\n6\n7\n8\n9";
        assertThatThrownBy(() -> svc.save(InvoiceSettings.builder().invoiceNotes(nine).build(), pa)).hasMessageContaining("At most 8");
    }
}
