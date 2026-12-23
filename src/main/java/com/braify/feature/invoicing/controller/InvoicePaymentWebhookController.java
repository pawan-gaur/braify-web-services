package com.braify.feature.invoicing.controller;

import com.braify.feature.invoicing.service.InvoicePaymentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Payment confirmations from Razorpay. Public: the signature is the credential. */
@RestController
@RequestMapping("/api/invoice-payments")
@RequiredArgsConstructor
@Tag(name = "Invoice payments", description = "Payment provider webhook")
public class InvoicePaymentWebhookController {

    private final InvoicePaymentService payments;

    @PostMapping("/razorpay/webhook")
    @Operation(summary = "Razorpay webhook (verified by the X-Razorpay-Signature header)")
    public Map<String, Boolean> razorpay(@RequestBody byte[] payload,   // raw bytes: the signature covers them exactly
                                         @RequestHeader(value = "X-Razorpay-Signature", required = false) String signature) {
        payments.handleWebhook(payload, signature);
        return Map.of("received", true);
    }
}
