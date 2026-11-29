package com.braify.feature.support.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.regex.Pattern;

/** Pure helpers that turn a Throwable into what a support ticket stores (no Spring, unit-tested). */
public final class ErrorDetails {

    private ErrorDetails() {}

    static final int MAX_MESSAGE = 2_000;
    static final int MAX_STACK = 20_000;
    private static final int MAX_FRAMES_PER_CAUSE = 40;
    private static final int MAX_CAUSE_DEPTH = 15;
    private static final String APP_PACKAGE = "com.braify.";

    // ── Root cause / frames ──────────────────────────────────────────────────

    /** Deepest cause (cycle-safe). */
    public static Throwable rootCause(Throwable t) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        while (cur.getCause() != null && cur.getCause() != cur && seen.add(cur) && seen.size() < MAX_CAUSE_DEPTH) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * First application frame of the root cause as {@code Class#method} (no line number, so the
     * same bug keeps one ticket across deploys); falls back to the first frame of any kind.
     */
    public static String topFrame(Throwable root) {
        StackTraceElement[] st = root.getStackTrace();
        if (st == null || st.length == 0) return null;
        for (StackTraceElement e : st) {
            if (e.getClassName().startsWith(APP_PACKAGE)) return frame(e);
        }
        // Library-only root cause: look through the wrapping chain for our code.
        return frame(st[0]);
    }

    private static String frame(StackTraceElement e) {
        String cls = e.getClassName();
        int lambda = cls.indexOf("$$");          // CGLIB / lambda proxies differ per run
        if (lambda > 0) cls = cls.substring(0, lambda);
        String method = e.getMethodName().replaceAll("\\$\\d+$", "").replaceAll("lambda\\$(\\w+)\\$\\d+", "lambda\\$$1");
        return cls + "#" + method;
    }

    /** First application frame anywhere in the cause chain (outermost first), else {@link #topFrame}. */
    public static String appFrame(Throwable t) {
        Throwable root = rootCause(t);
        for (StackTraceElement e : root.getStackTrace()) {
            if (e.getClassName().startsWith(APP_PACKAGE)) return frame(e);
        }
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && seen.add(cur) && seen.size() <= MAX_CAUSE_DEPTH; cur = cur.getCause()) {
            for (StackTraceElement e : cur.getStackTrace()) {
                if (e.getClassName().startsWith(APP_PACKAGE)) return frame(e);
            }
        }
        return topFrame(root);
    }

    /** Stack trace with "Caused by" chain, frames capped, redacted and truncated. */
    public static String stackTrace(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Throwable cur = t;
        boolean first = true;
        while (cur != null && seen.add(cur) && seen.size() <= MAX_CAUSE_DEPTH && sb.length() < MAX_STACK) {
            if (!first) sb.append("Caused by: ");
            sb.append(cur.getClass().getName());
            if (cur.getMessage() != null) sb.append(": ").append(cur.getMessage());
            sb.append('\n');
            StackTraceElement[] st = cur.getStackTrace();
            int n = Math.min(st.length, MAX_FRAMES_PER_CAUSE);
            for (int i = 0; i < n; i++) sb.append("\tat ").append(st[i]).append('\n');
            if (st.length > n) sb.append("\t... ").append(st.length - n).append(" more\n");
            first = false;
            cur = cur.getCause();
        }
        return truncate(redact(sb.toString()), MAX_STACK);
    }

    /** Message of the throwable (falls back to the root cause's, then the class name), redacted. */
    public static String message(Throwable t) {
        String m = t.getMessage();
        if (m == null || m.isBlank()) m = rootCause(t).getMessage();
        if (m == null || m.isBlank()) m = rootCause(t).getClass().getSimpleName();
        return truncate(redact(m), MAX_MESSAGE);
    }

    // ── Redaction ────────────────────────────────────────────────────────────

    private static final Pattern JWT = Pattern.compile("eyJ[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]{5,}\\.[A-Za-z0-9_-]*");
    private static final Pattern API_KEY = Pattern.compile("brfy_[A-Za-z0-9_-]+");
    private static final Pattern BEARER = Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]+");
    private static final Pattern SECRET_KV = Pattern.compile(
            "(?i)((?:password|passwd|pwd|secret|token|api[_-]?key|authorization|access[_-]?key|credential)s?\"?\\s*[=:]\\s*\"?)[^\\s\",;}&]+");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(\\b[a-z][a-z0-9+.-]*://)[^/\\s:@]+:[^/\\s@]+@");
    private static final Pattern LONG_SECRET = Pattern.compile("\\b[A-Za-z0-9+_-]{40,}={0,2}");

    /** Masks tokens, API keys, credentials and long secret-looking strings. */
    public static String redact(String s) {
        if (s == null) return null;
        s = JWT.matcher(s).replaceAll("[redacted-token]");
        s = API_KEY.matcher(s).replaceAll("brfy_[redacted]");
        s = BEARER.matcher(s).replaceAll("$1[redacted]");
        s = URL_CREDENTIALS.matcher(s).replaceAll("$1[redacted]@");
        s = SECRET_KV.matcher(s).replaceAll("$1[redacted]");
        s = LONG_SECRET.matcher(s).replaceAll("[redacted]");
        return s;
    }

    public static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max - 1) + "…";
    }

    // ── Fingerprint / reference ──────────────────────────────────────────────

    /** Stable grouping key: same place + same root exception type + same first app frame. */
    public static String fingerprint(String kind, String method, String endpointOrJob, String errorType, String frame) {
        String raw = String.join("|", nz(kind), nz(method), nz(endpointOrJob), nz(errorType), nz(frame));
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d, 0, 16);
        } catch (Exception e) {
            return Integer.toHexString(raw.hashCode());
        }
    }

    private static final char[] ALPHABET = "23456789ABCDEFGHJKLMNPQRSTUVWXYZ".toCharArray();   // no 0/O/1/I
    private static final SecureRandom RANDOM = new SecureRandom();
    public static final Pattern REFERENCE = Pattern.compile("^ERR-[23456789ABCDEFGHJKLMNPQRSTUVWXYZ]{6}$");

    /** Short code shown to the user, e.g. ERR-7F3K2Q. */
    public static String newReference() {
        char[] c = new char[6];
        for (int i = 0; i < c.length; i++) c[i] = ALPHABET[RANDOM.nextInt(ALPHABET.length)];
        return "ERR-" + new String(c);
    }

    // ── Database unreachable (infrastructure, not a code bug) ────────────────

    /**
     * The database couldn't be reached (server selection timeout, socket open / read failure).
     * Every job and endpoint fails the same way during such an outage, so these are grouped into
     * one "Database unreachable" ticket instead of one per place.
     */
    public static boolean isDatabaseUnavailable(Throwable t) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && seen.add(cur) && seen.size() <= MAX_CAUSE_DEPTH; cur = cur.getCause()) {
            if (cur instanceof com.mongodb.MongoTimeoutException
                    || cur instanceof com.mongodb.MongoSocketException
                    || cur instanceof com.mongodb.MongoServerUnavailableException) return true;
        }
        return false;
    }

    // ── Client disconnects (not bugs) ───────────────────────────────────────

    /** The browser went away mid-response — not a server bug, never ticketed. */
    public static boolean isClientDisconnect(Throwable t) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable cur = t; cur != null && seen.add(cur) && seen.size() <= MAX_CAUSE_DEPTH; cur = cur.getCause()) {
            String cls = cur.getClass().getName();
            if (cls.endsWith("ClientAbortException") || cls.endsWith("AsyncRequestNotUsableException")
                    || cls.endsWith("EofException")) return true;
            String m = cur.getMessage();
            if (cur instanceof java.io.IOException && m != null) {
                String lm = m.toLowerCase();
                if (lm.contains("broken pipe") || lm.contains("connection reset by peer")) return true;
            }
        }
        return false;
    }

    // ── Readable names ───────────────────────────────────────────────────────

    /** "sendDocument" → "Send document"; "ESignCreatorController" → "E sign creator". */
    public static String humanize(String identifier) {
        if (identifier == null || identifier.isBlank()) return null;
        String spaced = identifier
                .replaceAll("([a-z0-9])([A-Z])", "$1 $2")
                .replaceAll("([A-Z]+)([A-Z][a-z])", "$1 $2")
                .replace('_', ' ').trim().toLowerCase();
        return Character.toUpperCase(spaced.charAt(0)) + spaced.substring(1);
    }

    private static final Pattern OBJECT_ID = Pattern.compile("(?<=/)[0-9a-fA-F]{24}(?=/|$)");
    private static final Pattern UUID = Pattern.compile("(?<=/)[0-9a-fA-F-]{36}(?=/|$)");
    private static final Pattern NUMBER = Pattern.compile("(?<=/)\\d+(?=/|$)");
    private static final Pattern LONG_SEGMENT = Pattern.compile("(?<=/)[^/]{25,}(?=/|$)");

    /** Fallback when Spring didn't resolve a route pattern: replace ids / tokens with placeholders. */
    public static String normalizePath(String uri) {
        if (uri == null) return null;
        int q = uri.indexOf('?');
        if (q >= 0) uri = uri.substring(0, q);
        uri = OBJECT_ID.matcher(uri).replaceAll("{id}");
        uri = UUID.matcher(uri).replaceAll("{id}");
        uri = NUMBER.matcher(uri).replaceAll("{n}");
        uri = LONG_SEGMENT.matcher(uri).replaceAll("{value}");
        return truncate(uri, 300);
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
