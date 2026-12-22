package com.braify.shared;

import jakarta.servlet.http.HttpServletRequest;

import java.net.InetAddress;

/**
 * The caller's IP as seen by the reverse proxy (nginx) in front of the app.
 *
 * <p>Never trusts the FIRST {@code X-Forwarded-For} entry — a client can send that header itself
 * and nginx's {@code $proxy_add_x_forwarded_for} only appends to it. Order of preference:
 * {@code X-Real-IP} (set by nginx from {@code $remote_addr}), the LAST {@code X-Forwarded-For}
 * entry (added by nginx), then the socket address.
 */
public final class ClientIp {

    private ClientIp() {}

    public static String of(HttpServletRequest request) {
        String real = request.getHeader("X-Real-IP");
        if (isIpLiteral(real)) return real.trim();
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String[] parts = xff.split(",");
            String last = parts[parts.length - 1].trim();
            if (isIpLiteral(last)) return last;
        }
        return request.getRemoteAddr();
    }

    /**
     * Only something shaped like an IPv4 / IPv6 address is accepted from a header. The value ends
     * up in audit logs, signing evidence, reports and rate-limit keys, so free text (or a very
     * long string) from a request that reached the app without the proxy must never be taken.
     */
    static boolean isIpLiteral(String s) {
        if (s == null) return false;
        String t = s.trim();
        return t.length() >= 2 && t.length() <= 45 && t.matches("[0-9a-fA-F:.]+") && (t.indexOf('.') > 0 || t.indexOf(':') >= 0);
    }

    /**
     * True for a routable public address. Loopback / private / link-local mean the proxy didn't
     * forward the client IP, so per-IP limits must not apply (they would hit every user at once).
     */
    public static boolean isPublic(String ip) {
        if (ip == null || ip.isBlank()) return false;
        // Literal addresses only — never trigger a DNS lookup here.
        if (!ip.matches("[0-9a-fA-F:.]+")) return false;
        try {
            InetAddress a = InetAddress.getByName(ip);
            return !(a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress()
                    || a.isAnyLocalAddress() || a.isMulticastAddress()
                    || (a.getAddress().length == 16 && (a.getAddress()[0] & 0xfe) == 0xfc)); // IPv6 ULA fc00::/7
        } catch (Exception e) {
            return false;
        }
    }
}
