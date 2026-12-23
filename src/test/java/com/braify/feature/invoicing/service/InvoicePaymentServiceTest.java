package com.braify.feature.invoicing.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.invoicing.model.Invoice;
import com.braify.feature.invoicing.model.InvoicePaymentOrder;
import com.braify.feature.invoicing.model.InvoicePaymentOrder.Status;
import com.braify.feature.invoicing.service.PaymentGateway.GatewayPayment;
import com.braify.feature.support.service.ErrorReporter;
import com.braify.feature.user.model.AppUser;
import com.braify.shared.SchedulerLock;
import com.mongodb.client.result.UpdateResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.mongodb.core.FindAndReplaceOptions;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Query;
import org.springframework.data.mongodb.core.query.UpdateDefinition;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Uses the real InvoiceAccountsService, so the invoice's balance and status are checked end to end. */
class InvoicePaymentServiceTest {

    MongoTemplate mongo = mock(MongoTemplate.class);
    PaymentGateway gateway = mock(PaymentGateway.class);
    ErrorReporter errors = mock(ErrorReporter.class);
    InvoiceService invoices = mock(InvoiceService.class);
    InvoicePaymentService svc;
    Invoice inv;
    AppUser admin = AppUser.builder().id("u1").email("admin@acme.example").firstName("Asha").build();

    @BeforeEach
    void setUp() {
        svc = new InvoicePaymentService(mongo, new InvoiceAccountsService(mongo, invoices, mock(AuditLogService.class)),
                gateway, mock(SchedulerLock.class), errors);
        inv = InvoiceAccountsServiceTest.issued("1000.00", "0.00", "2099-12-31");
        when(invoices.get("inv1")).thenAnswer(i -> inv);
        when(gateway.isConfigured()).thenReturn(true);
        when(gateway.name()).thenReturn("Razorpay");
        when(gateway.publicKey()).thenReturn("rzp_test");
        when(gateway.decimals("KES")).thenReturn(2);
        when(gateway.decimals("RWF")).thenReturn(0);
        when(gateway.createOrder(anyLong(), any(), any(), any())).thenReturn("order_new");
        when(mongo.insert(any(InvoicePaymentOrder.class))).thenAnswer(i -> i.getArgument(0));
        when(mongo.updateFirst(any(Query.class), any(UpdateDefinition.class), eq(InvoicePaymentOrder.class)))
                .thenReturn(UpdateResult.acknowledged(1, 1L, null));
        saveWorks();
    }

    void saveWorks() {
        when(mongo.findAndReplace(any(Query.class), any(Invoice.class), any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class)))
                .thenAnswer(i -> i.getArgument(1));
    }

    InvoicePaymentOrder existing(String amount) {
        InvoicePaymentOrder o = InvoicePaymentOrder.builder().id("o1").orgId("org1").invoiceId("inv1").invoiceNumber(inv.getNumber())
                .status(Status.CREATED).gatewayOrderId("order_1").amount(new BigDecimal(amount))
                .amountMinor(new BigDecimal(amount).movePointRight(2).longValueExact()).currency("KES").build();
        when(mongo.findOne(any(Query.class), eq(InvoicePaymentOrder.class))).thenReturn(o);
        return o;
    }

    static GatewayPayment paid(long minor) { return new GatewayPayment("pay_1", "order_1", minor, "KES", "card", true, 0); }

    void webhook(GatewayPayment p) {
        when(gateway.verifiedPayment(any(), any())).thenReturn(p);
        svc.handleWebhook(new byte[0], "sig");
    }

    void verifyOrderSetTo(Status s) {
        verify(mongo).updateFirst(any(Query.class), argThat((UpdateDefinition u) -> u.getUpdateObject().toString().contains(s.name())), eq(InvoicePaymentOrder.class));
    }

    @Test void chargesTheFullBalanceInTheSmallestUnit() {
        inv.setBalance(new BigDecimal("600.50"));
        InvoicePaymentService.Checkout c = svc.start(inv, admin);
        assertThat(c.amount()).isEqualTo(60050);
        assertThat(c.orderId()).isEqualTo("order_new");
        assertThat(c.customerName()).isEqualTo("Asha");

        inv.setCurrency("RWF");
        inv.setBalance(new BigDecimal("25000"));
        assertThat(svc.start(inv, admin).amount()).isEqualTo(25000);   // no decimals: not x100
    }

    @Test void refusesInvoicesThatCannotBePaidOnline() {
        for (Invoice.Status s : List.of(Invoice.Status.PAID, Invoice.Status.VOID, Invoice.Status.DRAFT)) {
            inv.setStatus(s);
            assertThatThrownBy(() -> svc.start(inv, admin)).isInstanceOf(IllegalStateException.class);
        }
        inv.setStatus(Invoice.Status.OVERDUE);
        assertThat(svc.payable(inv)).isTrue();
        inv.setCurrency("XYZ");
        when(gateway.decimals("XYZ")).thenReturn(null);
        assertThat(svc.payable(inv)).isFalse();
        verify(gateway, never()).createOrder(anyLong(), any(), any(), any());
    }

    @Test void reusesTheOpenOrderSoTwoTabsCannotPayTwice() {
        existing("1000.00");
        assertThat(svc.start(inv, admin).orderId()).isEqualTo("order_1");
        verify(gateway, never()).createOrder(anyLong(), any(), any(), any());
    }

    @Test void replacesTheOrderWhenTheBalanceChanged() {
        existing("1000.00");
        inv.setBalance(new BigDecimal("400.00"));
        InvoicePaymentService.Checkout c = svc.start(inv, admin);
        assertThat(c.orderId()).isEqualTo("order_new");
        assertThat(c.amount()).isEqualTo(40000);
        verifyOrderSetTo(Status.SUPERSEDED);
    }

    @Test void doesNotAskForMoneyAgainWhenTheOrderWasAlreadyPaid() {
        existing("1000.00");
        when(gateway.paymentsForOrder("order_1")).thenReturn(List.of(paid(100000)));
        assertThatThrownBy(() -> svc.start(inv, admin)).hasMessageContaining("just received");
        assertThat(inv.getStatus()).isEqualTo(Invoice.Status.PAID);
    }

    @Test void webhookMarksTheInvoicePaidOnce() {
        existing("1000.00");
        webhook(paid(100000));
        webhook(paid(100000));   // duplicate delivery, before the order's own status was saved
        assertThat(inv.getStatus()).isEqualTo(Invoice.Status.PAID);
        assertThat(inv.getBalance()).isEqualByComparingTo("0");
        assertThat(inv.getPayments()).singleElement().satisfies(p -> {
            assertThat(p.getGatewayPaymentId()).isEqualTo("pay_1");
            assertThat(p.getMethod()).isEqualTo(Invoice.Payment.Method.CARD);
            assertThat(p.getRecordedBy()).isEqualTo("Razorpay");
        });
        verifyNoInteractions(errors);
    }

    @Test void retriesWhenTheInvoiceChangesAtTheSameMoment() {
        existing("1000.00");
        when(invoices.get("inv1")).thenAnswer(i -> InvoiceAccountsServiceTest.issued("1000.00", "0.00", "2099-12-31"));
        when(mongo.findAndReplace(any(Query.class), any(Invoice.class), any(FindAndReplaceOptions.class), eq(Invoice.class), eq("invoices"), eq(Invoice.class)))
                .thenReturn(null).thenAnswer(i -> i.getArgument(1));
        webhook(paid(100000));
        verifyOrderSetTo(Status.PAID);
    }

    @Test void moneyForAVoidedInvoiceGoesToReview() {
        existing("1000.00");
        inv.setStatus(Invoice.Status.VOID);
        webhook(paid(100000));
        assertThat(inv.getPayments()).isEmpty();
        verifyOrderSetTo(Status.NEEDS_REVIEW);
        verify(errors).reportJob(any(), argThat(e -> e.getMessage().contains("pay_1")), eq("org1"));
    }

    @Test void moneyAboveTheBalanceOrOfTheWrongAmountGoesToReview() {
        existing("1000.00");
        inv.setBalance(new BigDecimal("400.00"));   // a bank transfer was recorded meanwhile
        webhook(paid(100000));
        webhook(paid(1));
        assertThat(inv.getPayments()).isEmpty();
        verify(errors, times(2)).reportJob(any(), any(), eq("org1"));
    }

    @Test void uncapturedOrUnknownPaymentsAreIgnored() {
        webhook(paid(100000));   // unknown order
        existing("1000.00");
        webhook(new GatewayPayment("pay_1", "order_1", 100000, "KES", "card", false, 0));
        webhook(null);
        assertThat(inv.getPayments()).isEmpty();
    }

    @Test void onlinePaymentsAreRemovableOnlyAfterAFullRefund() {
        inv.getPayments().add(Invoice.Payment.builder().id("p1").gatewayPaymentId("pay_1").build());
        inv.getPayments().add(Invoice.Payment.builder().id("p2").build());
        svc.assertRemovable(inv, "p2");   // typed in by hand
        when(gateway.payment("pay_1")).thenReturn(paid(100000));
        assertThatThrownBy(() -> svc.assertRemovable(inv, "p1")).hasMessageContaining("Refund it in full");
        when(gateway.payment("pay_1")).thenReturn(new GatewayPayment("pay_1", "order_1", 100000, "KES", "card", false, 100000));
        svc.assertRemovable(inv, "p1");
    }
}
