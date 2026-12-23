package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.InvoicePaymentOrder;
import com.braify.feature.invoicing.model.InvoicePaymentOrder.Status;
import com.braify.feature.invoicing.service.PaymentGateway.GatewayPayment;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SchedulerLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.domain.Sort;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.Update;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Online payment of issued invoices. The server decides the amount (always the full balance) and
 * records a payment only from what the gateway itself says: a signed webhook, or a direct API
 * lookup. Nothing the browser reports is trusted, so the checkout callback only triggers a lookup.
 * Recording is idempotent, so those routes can overlap safely.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class InvoicePaymentService {

    /** Razorpay captures an authorised payment within 3 days at most. */
    static final int LOOKBACK_DAYS = 4;

    private final MongoTemplate mongo;
    private final InvoiceAccountsService accounts;
    private final PaymentGateway gateway;
    private final SchedulerLock schedulerLock;
    private final ErrorReporter errorReporter;

    /** What the browser needs to open the checkout. */
    public record Checkout(String key, String orderId, long amount, String currency, String invoiceNumber,
                           String customerName, String customerEmail) {}

    public boolean payable(Invoice inv) {
        return gateway.isConfigured() && inv.getStatus() != null && inv.getStatus().open()
                && inv.getBalance() != null && inv.getBalance().signum() > 0 && gateway.decimals(inv.getCurrency()) != null;
    }

    /** Opens (or reuses) the gateway order for the invoice's current balance. */
    public Checkout start(Invoice inv, AppUser by) {
        if (inv.getStatus() == Invoice.Status.PAID) throw new IllegalStateException("This invoice is already paid.");
        if (!payable(inv)) throw new IllegalStateException("This invoice can't be paid online.");
        long minor = inv.getBalance().movePointRight(gateway.decimals(inv.getCurrency())).longValueExact();

        InvoicePaymentOrder open = openOrder(inv.getId());
        if (open != null) {
            // The customer may have paid already, with the webhook still on its way.
            if (settle(open)) throw new IllegalStateException("A payment for this invoice was just received. Refresh to see it.");
            // Reusing the order means two tabs can't pay twice: the gateway accepts one payment per order.
            if (open.getAmountMinor() == minor && open.getCurrency().equals(inv.getCurrency())) return checkout(open, by);
            mongo.updateFirst(byStatus(open, Status.CREATED), new Update().set("status", Status.SUPERSEDED), InvoicePaymentOrder.class);
        }
        String id = UUID.randomUUID().toString();   // 36 characters: Razorpay receipts allow 40
        InvoicePaymentOrder order = InvoicePaymentOrder.builder()
                .id(id).orgId(inv.getOrgId()).invoiceId(inv.getId()).invoiceNumber(inv.getNumber())
                .status(Status.CREATED).gatewayOrderId(gateway.createOrder(minor, inv.getCurrency(), id, inv.getNumber()))
                .amount(inv.getBalance()).amountMinor(minor).currency(inv.getCurrency())
                .createdAt(LocalDateTime.now()).createdBy(by.getEmail())
                .build();
        try {
            return checkout(mongo.insert(order), by);
        } catch (DuplicateKeyException e) {
            throw new IllegalStateException("A payment was just started for this invoice. Please try again.");
        }
    }

    /** Asks the gateway whether the invoice's pending orders were paid, and records them if so. */
    public void refresh(String invoiceId) {
        if (!gateway.isConfigured()) return;
        mongo.find(Query.query(Criteria.where("invoiceId").is(invoiceId).and("status").in(Status.CREATED, Status.SUPERSEDED)
                        .and("createdAt").gte(LocalDateTime.now().minusDays(LOOKBACK_DAYS))).limit(20), InvoicePaymentOrder.class)
                .forEach(this::settle);
    }

    public void handleWebhook(byte[] payload, String signature) {
        GatewayPayment p = gateway.verifiedPayment(payload, signature);
        if (p == null || p.orderId() == null || !p.captured()) return;
        InvoicePaymentOrder order = mongo.findOne(Query.query(Criteria.where("gatewayOrderId").is(p.orderId())), InvoicePaymentOrder.class);
        if (order == null) {
            log.warn("{} payment {} is for an unknown order {}", gateway.name(), p.id(), p.orderId());
            return;
        }
        record(order, p);
    }

    /** Catches payments whose webhook never arrived. */
    @Scheduled(cron = "0 20 * * * *", zone = "UTC")
    public void reconcile() {
        if (!gateway.isConfigured()) return;
        schedulerLock.runLocked("invoice-payment-reconcile", Duration.ofMinutes(50), () -> {
            try {
                Query pending = Query.query(Criteria.where("status").in(Status.CREATED, Status.SUPERSEDED)
                                .and("createdAt").gte(LocalDateTime.now().minusDays(LOOKBACK_DAYS)))
                        .with(Sort.by(Sort.Direction.DESC, "createdAt")).limit(200);
                for (InvoicePaymentOrder o : mongo.find(pending, InvoicePaymentOrder.class)) {
                    try {
                        settle(o);
                    } catch (Exception e) {
                        log.error("Could not reconcile payment order {}: {}", o.getGatewayOrderId(), e.getMessage());
                        errorReporter.reportJob("Invoice payment reconciliation", e, o.getOrgId());
                    }
                }
            } catch (Exception e) {
                log.error("Invoice payment reconciliation failed: {}", e.getMessage(), e);
                errorReporter.reportJob("Invoice payment reconciliation", e);
            }
        });
    }

    /** A gateway payment may only be taken off an invoice once the money went back to the customer. */
    public void assertRemovable(Invoice inv, String paymentId) {
        inv.getPayments().stream().filter(p -> p.getId().equals(paymentId) && p.getGatewayPaymentId() != null).findFirst().ifPresent(p -> {
            GatewayPayment gp = gateway.payment(p.getGatewayPaymentId());
            if (gp.refundedMinor() < gp.amountMinor()) {
                throw new IllegalStateException("This was paid online. Refund it in full in " + gateway.name() + " first, then remove it here.");
            }
        });
    }

    // ── helpers ──────────────────────────────────────────────────────────────

    /** @return true when the gateway has taken a payment on this order */
    private boolean settle(InvoicePaymentOrder order) {
        for (GatewayPayment p : gateway.paymentsForOrder(order.getGatewayOrderId())) {
            if (p.captured()) {
                record(order, p);
                return true;
            }
        }
        return false;
    }

    private void record(InvoicePaymentOrder order, GatewayPayment p) {
        if (!order.getStatus().pending()) return;
        String problem = null;
        if (p.amountMinor() != order.getAmountMinor() || !order.getCurrency().equals(p.currency())) {
            problem = "the amount received differs from the amount requested";
        } else {
            try {
                accounts.recordGatewayPayment(order.getInvoiceId(), order.getAmount(), p.id(), method(p.method()), gateway.name());
            } catch (InvoiceAccountsService.CannotApplyPayment e) {
                problem = e.getMessage();
            }
        }
        Update u = new Update().set("status", problem == null ? Status.PAID : Status.NEEDS_REVIEW)
                .set("gatewayPaymentId", p.id()).set("settledAt", LocalDateTime.now());
        if (problem != null) u.set("reviewReason", problem);
        boolean first = mongo.updateFirst(byStatus(order, Status.CREATED, Status.SUPERSEDED), u, InvoicePaymentOrder.class).getModifiedCount() > 0;
        if (first && problem != null) {
            // Money is held without a matching invoice: open a support ticket so someone refunds or reassigns it.
            String msg = gateway.name() + " payment " + p.id() + " for invoice " + order.getInvoiceNumber()
                    + " was received but not recorded: " + problem + ". Refund it or record it by hand.";
            log.error(msg);
            errorReporter.reportJob("Online invoice payment needs review", new IllegalStateException(msg), order.getOrgId());
        }
    }

    private InvoicePaymentOrder openOrder(String invoiceId) {
        return mongo.findOne(Query.query(Criteria.where("invoiceId").is(invoiceId).and("status").is(Status.CREATED)), InvoicePaymentOrder.class);
    }

    private static Query byStatus(InvoicePaymentOrder o, Status... from) {
        return Query.query(Criteria.where("_id").is(o.getId()).and("status").in(List.of(from)));
    }

    private Checkout checkout(InvoicePaymentOrder o, AppUser by) {
        return new Checkout(gateway.publicKey(), o.getGatewayOrderId(), o.getAmountMinor(), o.getCurrency(), o.getInvoiceNumber(),
                fullName(by), by.getEmail());
    }

    private static String fullName(AppUser u) {
        return Stream.of(u.getFirstName(), u.getLastName()).filter(Objects::nonNull).collect(Collectors.joining(" ")).trim();
    }

    private static Invoice.Payment.Method method(String m) {
        return switch (m == null ? "" : m) {
            case "card" -> Invoice.Payment.Method.CARD;
            case "netbanking", "bank_transfer" -> Invoice.Payment.Method.BANK_TRANSFER;
            default -> Invoice.Payment.Method.OTHER;
        };
    }
}
