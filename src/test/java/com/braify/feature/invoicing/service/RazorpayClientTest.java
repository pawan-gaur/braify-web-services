package com.braify.feature.invoicing.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RazorpayClientTest {

    static RazorpayClient client(String base) { return new RazorpayClient("rzp_test_k", "s3cret", "whsec", base); }
    static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    static String sign(byte[] body) { return HexFormat.of().formatHex(RazorpayClient.hmacSha256("whsec", body)); }

    static byte[] event(String type) {
        return bytes("""
            {"event":"%s","payload":{"payment":{"entity":{"id":"pay_1","order_id":"order_1","amount":10000,
            "currency":"USD","status":"captured","method":"card","notes":{"n":"Café"}}}}}""".formatted(type));
    }

    @Test void acceptsAGenuineWebhook() {
        byte[] body = event("payment.captured");
        PaymentGateway.GatewayPayment p = client("").verifiedPayment(body, sign(body));
        assertThat(p.id()).isEqualTo("pay_1");
        assertThat(p.orderId()).isEqualTo("order_1");
        assertThat(p.amountMinor()).isEqualTo(10000);
        assertThat(p.captured()).isTrue();
    }

    @Test void rejectsForgedOrUnsignedWebhooks() {
        byte[] body = event("payment.captured");
        String good = sign(body);
        byte[] tampered = bytes(new String(body, StandardCharsets.UTF_8).replace("10000", "99999"));
        assertThatThrownBy(() -> client("").verifiedPayment(tampered, good)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> client("").verifiedPayment(body, null)).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> client("").verifiedPayment(body, "zz")).isInstanceOf(SecurityException.class);
        assertThatThrownBy(() -> new RazorpayClient("k", "s", "", "").verifiedPayment(body, good)).isInstanceOf(IllegalStateException.class);
    }

    @Test void ignoresOtherEvents() {
        byte[] body = event("payment.failed");
        assertThat(client("").verifiedPayment(body, sign(body))).isNull();
    }

    /** Our invoices round with Java's decimals; the amounts sent to Razorpay use Razorpay's. */
    @Test void currencyDecimalsMatchInvoiceRounding() {
        RazorpayClient.DECIMALS.forEach((c, d) -> assertThat(InvoiceCalculator.scale(c)).as(c).isEqualTo(d));
    }

    @Test void createsAnOrderAndReportsProviderErrors() throws Exception {
        AtomicReference<String> auth = new AtomicReference<>(), sent = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/orders", ex -> {
            auth.set(ex.getRequestHeaders().getFirst("Authorization"));
            sent.set(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            boolean ok = sent.get().contains("\"amount\":10000");
            byte[] out = bytes(ok ? "{\"id\":\"order_9\"}" : "{\"error\":{\"description\":\"Amount too small\"}}");
            ex.sendResponseHeaders(ok ? 200 : 400, out.length);
            ex.getResponseBody().write(out);
            ex.close();
        });
        server.start();
        try {
            RazorpayClient c = client("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertThat(c.createOrder(10000, "USD", "r1", "INV-2026-0001")).isEqualTo("order_9");
            assertThat(auth.get()).isEqualTo("Basic " + Base64.getEncoder().encodeToString(bytes("rzp_test_k:s3cret")));
            assertThat(sent.get()).contains("\"currency\":\"USD\"").contains("\"receipt\":\"r1\"");
            assertThatThrownBy(() -> c.createOrder(1, "USD", "r2", "INV-2026-0001")).hasMessageContaining("Amount too small");
        } finally {
            server.stop(0);
        }
    }
}
