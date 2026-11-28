package com.braify.config.infra.email;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class EmailDispatcherCcTest {

    @Test
    void dropsMalformedBlankDuplicateAndRecipientAddresses() {
        List<String> cc = Arrays.asList(" ops@example.com ", "OPS@example.com", "", null,
                "bad address@example.com", "a@b.com;c@d.com", "Name <x@example.com>", "no-at-sign",
                "to@example.com", "second@example.org");
        assertThat(EmailDispatcher.cleanCc("To@Example.com", cc))
                .containsExactly("ops@example.com", "second@example.org");
    }

    @Test
    void nullAndEmptyPassThrough() {
        assertThat(EmailDispatcher.cleanCc("a@b.com", null)).isNull();
        assertThat(EmailDispatcher.cleanCc("a@b.com", List.of())).isEmpty();
    }
}
