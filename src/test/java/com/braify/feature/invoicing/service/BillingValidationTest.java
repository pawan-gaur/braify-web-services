package com.braify.feature.invoicing.service;

import com.braify.feature.invoicing.model.BillingMetric;
import com.braify.feature.invoicing.model.OrgBillingProfile.Tax;
import com.braify.feature.invoicing.model.RateCard;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BillingValidationTest {

    @Test void currencies() {
        assertThat(BillingValidation.currency(" kes ")).isEqualTo("KES");
        assertThatThrownBy(() -> BillingValidation.currency("XYZ1")).hasMessageContaining("Unknown currency");
        assertThatThrownBy(() -> BillingValidation.currency(" ")).hasMessageContaining("required");
    }

    @Test void amounts() {
        assertThat(BillingValidation.amount(new BigDecimal("12.50"), 2, "Fee")).isEqualByComparingTo("12.5");
        assertThat(BillingValidation.amount(new BigDecimal("100"), 2, "Fee").toPlainString()).isEqualTo("100");
        assertThat(BillingValidation.amount(null, 2, "Fee")).isEqualByComparingTo("0");
        assertThatThrownBy(() -> BillingValidation.amount(new BigDecimal("1.234"), 2, "Fee")).hasMessageContaining("2 decimals");
        assertThatThrownBy(() -> BillingValidation.amount(new BigDecimal("-1"), 2, "Fee")).hasMessageContaining("negative");
    }

    @Test void rateCardIsNormalised() {
        Map<BillingMetric, RateCard.MetricPrice> m = new HashMap<>();
        m.put(BillingMetric.EMAILS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.0015")).included(1000).build());
        m.put(null, RateCard.MetricPrice.builder().build());
        RateCard c = RateCard.builder().currency("usd").monthlyFee(new BigDecimal("49.00")).metrics(m).build();
        BillingValidation.rateCard(c);
        assertThat(c.getCurrency()).isEqualTo("USD");
        assertThat(c.getMetrics()).containsOnlyKeys(BillingMetric.EMAILS);
        assertThat(c.getMetrics().get(BillingMetric.EMAILS).getUnitPrice()).isEqualByComparingTo("0.0015");

        m.put(BillingMetric.SMS, RateCard.MetricPrice.builder().unitPrice(new BigDecimal("0.1234567")).build());
        RateCard bad = RateCard.builder().currency("USD").metrics(m).build();
        assertThatThrownBy(() -> BillingValidation.rateCard(bad)).hasMessageContaining("6 decimals");
        m.put(BillingMetric.SMS, RateCard.MetricPrice.builder().included(-1).build());
        assertThatThrownBy(() -> BillingValidation.rateCard(RateCard.builder().currency("USD").metrics(m).build()))
                .hasMessageContaining("negative");
    }

    @Test void taxes() {
        assertThat(BillingValidation.taxes(List.of(new Tax(" VAT ", new BigDecimal("16"))))).singleElement()
                .satisfies(t -> assertThat(t.getName()).isEqualTo("VAT"));
        assertThat(BillingValidation.taxes(Arrays.asList(new Tax("", null), null))).isEmpty();   // blank rows ignored
        assertThatThrownBy(() -> BillingValidation.taxes(List.of(new Tax("A", BigDecimal.ONE), new Tax("B", BigDecimal.ONE), new Tax("C", BigDecimal.ONE))))
                .hasMessageContaining("At most 2");
        assertThatThrownBy(() -> BillingValidation.taxes(List.of(new Tax("VAT", new BigDecimal("101"))))).hasMessageContaining("100%");
        assertThatThrownBy(() -> BillingValidation.taxes(List.of(new Tax(null, BigDecimal.TEN)))).hasMessageContaining("name");
        assertThatThrownBy(() -> BillingValidation.taxes(List.of(new Tax("GST", null)))).hasMessageContaining("rate is required");
    }

    @Test void emails() {
        assertThat(BillingValidation.emails(Arrays.asList(" A@x.com", "a@x.com", "", null, "b@y.co")))
                .containsExactly("a@x.com", "b@y.co");
        assertThatThrownBy(() -> BillingValidation.emails(List.of("nope"))).hasMessageContaining("Invalid email");
        assertThatThrownBy(() -> BillingValidation.emails(java.util.stream.IntStream.range(0, 11).mapToObj(i -> i + "@x.com").toList()))
                .hasMessageContaining("At most 10");
    }

    @Test void termsAndText() {
        assertThat(BillingValidation.paymentTerms(30)).isEqualTo(30);
        assertThatThrownBy(() -> BillingValidation.paymentTerms(91)).isInstanceOf(IllegalArgumentException.class);
        assertThat(BillingValidation.text("  ", 10, "x")).isNull();
        assertThatThrownBy(() -> BillingValidation.text("x".repeat(11), 10, "Name")).hasMessageContaining("too long");
    }
}
