package com.braify.feature.invoicing.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/** Minimal Razorpay REST client (Orders, Payments, webhook signature); no SDK, like StripeClient. */
@Slf4j
@Component
public class RazorpayClient implements PaymentGateway {

    /**
     * Currencies offered for online payment, with Razorpay's decimals
     * (razorpay.com/docs/payments/international-payments). A wrong value here charges 100x too much
     * or too little, so add a currency only after checking that table.
     */
    static final Map<String, Integer> DECIMALS = Map.ofEntries(
            Map.entry("USD", 2), Map.entry("EUR", 2), Map.entry("GBP", 2), Map.entry("INR", 2),
            Map.entry("KES", 2), Map.entry("RWF", 0), Map.entry("UGX", 0), Map.entry("TZS", 2),
            Map.entry("ZAR", 2), Map.entry("NGN", 2), Map.entry("AED", 2), Map.entry("CAD", 2),
            Map.entry("AUD", 2), Map.entry("SGD", 2));

    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ObjectMapper mapper = new ObjectMapper();

    private final String keyId;
    private final String keySecret;
    private final String webhookSecret;
    private final String apiBase;

    public RazorpayClient(@Value("${razorpay.key-id:}") String keyId,
                          @Value("${razorpay.key-secret:}") String keySecret,
                          @Value("${razorpay.webhook-secret:}") String webhookSecret,
                          @Value("${razorpay.api-base:https://api.razorpay.com/v1/}") String apiBase) {
        this.keyId = keyId;
        this.keySecret = keySecret;
        this.webhookSecret = webhookSecret;
        this.apiBase = apiBase;
    }

    @Override public String name() { return "Razorpay"; }

    @Override public boolean isConfigured() { return !keyId.isBlank() && !keySecret.isBlank(); }

    @Override public String publicKey() { return keyId; }

    @Override public Integer decimals(String currency) { return currency == null ? null : DECIMALS.get(currency); }

    @Override
    public String createOrder(long amountMinor, String currency, String receipt, String invoiceNumber) {
        try {
            String body = mapper.writeValueAsString(Map.of(
                    "amount", amountMinor, "currency", currency, "receipt", receipt,
                    "notes", Map.of("invoice", invoiceNumber)));
            JsonNode order = send(base("orders").header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(), "orders");
            String id = order.path("id").asText("");
            if (id.isEmpty()) throw new IllegalStateException("Payment provider returned no order");
            return id;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("Could not build the payment request", e);
        }
    }

    @Override
    public List<GatewayPayment> paymentsForOrder(String orderId) {
        String path = "orders/" + enc(orderId) + "/payments";
        List<GatewayPayment> out = new ArrayList<>();
        for (JsonNode p : send(base(path).GET().build(), path).path("items")) out.add(toPayment(p));
        return out;
    }

    @Override
    public GatewayPayment payment(String paymentId) {
        String path = "payments/" + enc(paymentId);
        return toPayment(send(base(path).GET().build(), path));
    }

    @Override
    public GatewayPayment verifiedPayment(byte[] payload, String signature) {
        if (webhookSecret.isBlank()) throw new IllegalStateException("razorpay.webhook-secret is not configured");
        if (signature == null || payload == null) throw new SecurityException("Missing Razorpay signature");
        byte[] given;
        try { given = HexFormat.of().parseHex(signature.trim()); }
        catch (IllegalArgumentException e) { throw new SecurityException("Malformed Razorpay signature"); }
        if (!MessageDigest.isEqual(hmacSha256(webhookSecret, payload), given)) {
            throw new SecurityException("Invalid Razorpay signature");
        }
        JsonNode event;
        try { event = mapper.readTree(payload); }
        catch (Exception e) { throw new IllegalArgumentException("Invalid webhook payload"); }
        String type = event.path("event").asText("");
        if (!"payment.captured".equals(type) && !"order.paid".equals(type)) return null;
        return toPayment(event.path("payload").path("payment").path("entity"));
    }

    private static GatewayPayment toPayment(JsonNode p) {
        return new GatewayPayment(p.path("id").asText(null), p.path("order_id").asText(null), p.path("amount").asLong(),
                p.path("currency").asText(null), p.path("method").asText(null),
                "captured".equals(p.path("status").asText()), p.path("amount_refunded").asLong(0));
    }

    static byte[] hmacSha256(String secret, byte[] data) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(data);
        } catch (Exception e) {
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    private HttpRequest.Builder base(String path) {
        if (!isConfigured()) throw new IllegalStateException("Online payment is not available.");
        String basic = Base64.getEncoder().encodeToString((keyId + ":" + keySecret).getBytes(StandardCharsets.UTF_8));
        return HttpRequest.newBuilder(URI.create(apiBase + path)).timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic " + basic);
    }

    private JsonNode send(HttpRequest req, String path) {
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() >= 300) {
                String msg = "Payment request failed";
                try { msg = mapper.readTree(res.body()).path("error").path("description").asText(msg); }
                catch (Exception ignored) { /* not JSON */ }
                log.error("Razorpay {} failed ({}): {}", path, res.statusCode(), msg);
                // A 401 is about Braify's own keys: nothing the customer can act on.
                throw new IllegalStateException(res.statusCode() == 401
                        ? "Online payment is temporarily unavailable." : "Payment provider error: " + msg);
            }
            return mapper.readTree(res.body());
        } catch (IllegalStateException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Payment provider request interrupted", e);
        } catch (Exception e) {
            log.error("Razorpay {} call failed: {}", path, e.getMessage());
            throw new IllegalStateException("Could not reach the payment provider. Please try again.", e);
        }
    }

    private static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
}
