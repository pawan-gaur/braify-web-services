package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.InvoiceSettings;
import com.braify.feature.storage.model.StoragePurpose;
import com.braify.feature.storage.model.StoredFile;
import com.braify.feature.storage.service.StorageService;
import com.braify.feature.user.model.AppUser;
import lombok.RequiredArgsConstructor;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/** Braify's seller details and invoice design (singleton). */
@Service
@RequiredArgsConstructor
public class InvoiceSettingsService {

    static final String DEFAULT_COLOR = "#4F46E5";
    static final int MAX_NOTES = 8;
    private static final Pattern HEX = Pattern.compile("^#[0-9A-Fa-f]{6}$");
    /** Formats the PDF renderer can draw. */
    static final Set<String> LOGO_TYPES = Set.of("image/png", "image/jpeg", "image/gif");

    private final MongoTemplate mongo;
    private final StorageService storage;

    public InvoiceSettings get() {
        InvoiceSettings s = mongo.findById(InvoiceSettings.SINGLETON_ID, InvoiceSettings.class);
        return s != null ? s : InvoiceSettings.builder().id(InvoiceSettings.SINGLETON_ID).build();
    }

    public InvoiceSettings save(InvoiceSettings in, AppUser by) {
        InvoiceSettings s = get();
        s.setSeller(BillingValidation.billTo(in.getSeller()));
        s.setSellerEmail(in.getSellerEmail() == null || in.getSellerEmail().isBlank() ? null
                : BillingValidation.emails(List.of(in.getSellerEmail())).get(0));
        s.setSellerPhone(BillingValidation.text(in.getSellerPhone(), 40, "Phone"));
        s.setSellerWebsite(BillingValidation.text(in.getSellerWebsite(), BillingValidation.MAX_TEXT, "Website"));
        s.setPaymentInstructions(BillingValidation.text(in.getPaymentInstructions(), BillingValidation.MAX_LONG_TEXT, "Payment instructions"));
        s.setFooterNote(BillingValidation.text(in.getFooterNote(), BillingValidation.MAX_NOTE, "Footer note"));
        s.setBrandColor(color(in.getBrandColor()));
        String notes = BillingValidation.text(in.getInvoiceNotes(), BillingValidation.MAX_LONG_TEXT, "Invoice notes");
        if (noteLines(notes).size() > MAX_NOTES) throw new IllegalArgumentException("At most " + MAX_NOTES + " notes");
        s.setInvoiceNotes(notes);
        s.setLogoFileId(logo(in.getLogoFileId(), by));
        s.setUpdatedAt(LocalDateTime.now());
        s.setUpdatedBy(by != null ? by.getEmail() : null);
        return mongo.save(s);
    }

    static String color(String c) {
        if (c == null || c.isBlank()) return null;
        String v = c.trim();
        if (!HEX.matcher(v).matches()) throw new IllegalArgumentException("Brand colour must look like #4F46E5");
        return v.toUpperCase();
    }

    /** The uploaded logo must be the caller's own BRANDING_LOGO upload in a format the PDF can draw. */
    private String logo(String fileId, AppUser by) {
        if (fileId == null || fileId.isBlank()) return null;
        StoredFile f = storage.getForUser(fileId, StoragePurpose.BRANDING_LOGO, by);
        if (f.getContentType() == null || !LOGO_TYPES.contains(f.getContentType().toLowerCase())) {
            throw new IllegalArgumentException("Use a PNG or JPEG logo (SVG and WebP can't be printed on the PDF).");
        }
        return f.getId();
    }

    /** One note per non-blank line, leading bullets / dashes removed. */
    public static List<String> noteLines(String notes) {
        if (notes == null) return List.of();
        return Arrays.stream(notes.split("\\R")).map(l -> l.trim().replaceFirst("^[•\\-*]+\\s*", ""))
                .filter(l -> !l.isEmpty()).toList();
    }
}
