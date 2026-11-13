package com.braify.shared;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import static org.assertj.core.api.Assertions.assertThat;

class ClientIpTest {

    @Test
    void prefersXRealIp() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.addHeader("X-Real-IP", "203.0.113.7");
        r.addHeader("X-Forwarded-For", "1.2.3.4, 203.0.113.7");
        assertThat(ClientIp.of(r)).isEqualTo("203.0.113.7");
    }

    @Test
    void usesLastForwardedHopNotTheSpoofableFirst() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.addHeader("X-Forwarded-For", "6.6.6.6, 198.51.100.9");   // client-sent first entry
        assertThat(ClientIp.of(r)).isEqualTo("198.51.100.9");
    }

    @Test
    void fallsBackToSocketAddress() {
        MockHttpServletRequest r = new MockHttpServletRequest();
        r.setRemoteAddr("192.0.2.1");
        assertThat(ClientIp.of(r)).isEqualTo("192.0.2.1");
    }

    @Test
    void publicVersusInternalAddresses() {
        assertThat(ClientIp.isPublic("8.8.8.8")).isTrue();
        assertThat(ClientIp.isPublic("2001:4860:4860::8888")).isTrue();
        assertThat(ClientIp.isPublic("127.0.0.1")).isFalse();
        assertThat(ClientIp.isPublic("10.1.2.3")).isFalse();
        assertThat(ClientIp.isPublic("192.168.0.5")).isFalse();
        assertThat(ClientIp.isPublic("169.254.169.254")).isFalse();
        assertThat(ClientIp.isPublic("fd00::1")).isFalse();
        assertThat(ClientIp.isPublic("example.com")).isFalse();   // never resolves names
        assertThat(ClientIp.isPublic(null)).isFalse();
    }
}
