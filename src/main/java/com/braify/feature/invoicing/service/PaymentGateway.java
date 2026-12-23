package com.braify.feature.invoicing.service;

import java.util.List;

/** What invoice payments need from an online payment provider (today: {@link RazorpayClient}). */
public interface PaymentGateway {

    /** A payment as the provider reports it; {@code amountMinor} is in the currency's smallest unit. */
    record GatewayPayment(String id, String orderId, long amountMinor, String currency, String method,
                          boolean captured, long refundedMinor) {}

    String name();

    boolean isConfigured();

    /** Public key the browser checkout needs. */
    String publicKey();

    /** Decimals the provider uses for a currency, or null when the currency isn't offered. */
    Integer decimals(String currency);

    /** @return the provider's order id */
    String createOrder(long amountMinor, String currency, String receipt, String invoiceNumber);

    List<GatewayPayment> paymentsForOrder(String orderId);

    GatewayPayment payment(String paymentId);

    /**
     * Verifies a webhook's signature and returns the successful payment it announces, or null for
     * events that don't matter here.
     *
     * @throws SecurityException when the signature is missing or wrong
     */
    GatewayPayment verifiedPayment(byte[] payload, String signature);
}
