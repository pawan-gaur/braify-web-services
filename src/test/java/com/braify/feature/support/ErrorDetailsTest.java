package com.braify.feature.support;

import com.braify.feature.support.service.ErrorDetails;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class ErrorDetailsTest {

    static RuntimeException fromLineA() { return new RuntimeException("a"); }
    static RuntimeException twoLines(boolean first) {
        if (first) return new RuntimeException("first line, id 123");
        return new RuntimeException("second line, id 456");   // different line + message, same method
    }
    static RuntimeException otherMethod() { return new RuntimeException("c"); }

    static String fp(Throwable t) {
        Throwable root = ErrorDetails.rootCause(t);
        return ErrorDetails.fingerprint("REQUEST", "GET", "/api/x/{id}", root.getClass().getName(), ErrorDetails.appFrame(t));
    }

    @Test void sameMethodDifferentLinesAndMessagesGroupTogether() {
        // Both created in this test class's helpers, which live in com.braify — the app frame is the helper.
        RuntimeException a = twoLines(true), b = twoLines(false);
        assertThat(a.getStackTrace()[0].getLineNumber()).isNotEqualTo(b.getStackTrace()[0].getLineNumber());
        assertThat(fp(a)).isEqualTo(fp(b));
        a = fromLineA();
        assertThat(ErrorDetails.appFrame(a)).endsWith("ErrorDetailsTest#fromLineA").doesNotContain(":");
    }

    @Test void differentPlaceOrTypeOrEndpointIsADifferentTicket() {
        assertThat(fp(fromLineA())).isNotEqualTo(fp(otherMethod()));
        assertThat(fp(fromLineA())).isNotEqualTo(fp(new IllegalStateException("a")));
        Throwable t = fromLineA();
        String root = t.getClass().getName(), frame = ErrorDetails.appFrame(t);
        assertThat(ErrorDetails.fingerprint("REQUEST", "GET", "/api/a", root, frame))
                .isNotEqualTo(ErrorDetails.fingerprint("REQUEST", "POST", "/api/a", root, frame))
                .isNotEqualTo(ErrorDetails.fingerprint("REQUEST", "GET", "/api/b", root, frame))
                .isNotEqualTo(ErrorDetails.fingerprint("JOB", null, "/api/a", root, frame));
    }

    @Test void groupsOnTheRootCause() {
        Throwable wrapped = new RuntimeException("Failed to send", new IOException("disk"));
        assertThat(ErrorDetails.rootCause(wrapped)).isInstanceOf(IOException.class);
        assertThat(ErrorDetails.message(ErrorDetails.rootCause(wrapped))).isEqualTo("disk");
        RuntimeException cyclic = new RuntimeException("x");
        RuntimeException other = new RuntimeException("y", cyclic);
        cyclic.initCause(other);
        assertThat(ErrorDetails.rootCause(cyclic)).isNotNull();   // no infinite loop
        assertThat(ErrorDetails.stackTrace(cyclic)).contains("Caused by");
    }

    @Test void libraryOnlyStackFallsBackToFirstFrame() {
        RuntimeException e = new RuntimeException("lib");
        e.setStackTrace(new StackTraceElement[]{ new StackTraceElement("org.lib.Thing", "go", "Thing.java", 10) });
        assertThat(ErrorDetails.appFrame(e)).isEqualTo("org.lib.Thing#go");
        RuntimeException none = new RuntimeException("none");
        none.setStackTrace(new StackTraceElement[0]);
        assertThat(ErrorDetails.appFrame(none)).isNull();
    }

    @Test void appFrameIgnoresProxyAndLambdaSuffixes() {
        RuntimeException e = new RuntimeException("p");
        e.setStackTrace(new StackTraceElement[]{
                new StackTraceElement("org.springframework.X", "invoke", "X.java", 1),
                new StackTraceElement("com.braify.feature.a.Svc$$SpringCGLIB$$0", "lambda$send$3", "Svc.java", 42)});
        assertThat(ErrorDetails.appFrame(e)).isEqualTo("com.braify.feature.a.Svc#lambda$send");
    }

    @Test void secretsAreRedacted() {
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJhQGIuY29tIn0.abcDEF123_-xyz";
        String s = ErrorDetails.redact("token " + jwt + " key brfy_abcd1234efgh password=hunter2 "
                + "url mongodb+srv://user:pa55@cluster0.example.net/db Bearer abc.def.ghi "
                + "secret: s3cr3t long AKIAABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdef");
        assertThat(s).doesNotContain(jwt).doesNotContain("brfy_abcd1234efgh").doesNotContain("hunter2")
                .doesNotContain("pa55").doesNotContain("abc.def.ghi").doesNotContain("s3cr3t")
                .doesNotContain("AKIAABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789abcdef")
                .contains("cluster0.example.net");
        // Ordinary text and ids survive.
        assertThat(ErrorDetails.redact("Template 65f1a2b3c4d5e6f7a8b9c0d1 failed for jane@acme.com"))
                .isEqualTo("Template 65f1a2b3c4d5e6f7a8b9c0d1 failed for jane@acme.com");
    }

    @Test void messageAndStackAreTruncatedAndRedacted() {
        String huge = "x ".repeat(5_000);
        assertThat(ErrorDetails.message(new RuntimeException(huge)).length()).isLessThanOrEqualTo(2_000);
        RuntimeException deep = new RuntimeException("password=topsecret");
        assertThat(ErrorDetails.stackTrace(deep)).contains("[redacted]").doesNotContain("topsecret").contains("\tat ");
        assertThat(ErrorDetails.message(new NullPointerException())).isEqualTo("NullPointerException");
    }

    @Test void referenceFormat() {
        for (int i = 0; i < 200; i++) {
            String r = ErrorDetails.newReference();
            assertThat(r).matches(ErrorDetails.REFERENCE.pattern());
            assertThat(r.substring(4)).doesNotContain("0").doesNotContain("O").doesNotContain("1").doesNotContain("I");
        }
    }

    @Test void clientDisconnectsAreNotBugs() {
        assertThat(ErrorDetails.isClientDisconnect(new IOException("Broken pipe"))).isTrue();
        assertThat(ErrorDetails.isClientDisconnect(new RuntimeException("w", new IOException("Connection reset by peer")))).isTrue();
        assertThat(ErrorDetails.isClientDisconnect(new IOException("disk full"))).isFalse();
        assertThat(ErrorDetails.isClientDisconnect(new RuntimeException("Broken pipe"))).isFalse();
    }

    @Test void readableNamesAndPaths() {
        assertThat(ErrorDetails.humanize("sendDocument")).isEqualTo("Send document");
        assertThat(ErrorDetails.humanize("ESignCreator")).isEqualTo("E sign creator");
        assertThat(ErrorDetails.normalizePath("/api/esign/documents/65f1a2b3c4d5e6f7a8b9c0d1/send?x=1"))
                .isEqualTo("/api/esign/documents/{id}/send");
        assertThat(ErrorDetails.normalizePath("/api/esign/sign/eyJhbGciOiJIUzI1NiJ9.eyJzdWIi.abc/submit"))
                .isEqualTo("/api/esign/sign/{value}/submit");
        assertThat(ErrorDetails.normalizePath("/api/items/42")).isEqualTo("/api/items/{n}");
    }

    @Test void recognisesDatabaseOutages() {
        assertThat(ErrorDetails.isDatabaseUnavailable(new RuntimeException("x", new com.mongodb.MongoTimeoutException("t")))).isTrue();
        assertThat(ErrorDetails.isDatabaseUnavailable(new com.mongodb.MongoSocketReadException("r", new com.mongodb.ServerAddress()))).isTrue();
        assertThat(ErrorDetails.isDatabaseUnavailable(new IllegalStateException("bug"))).isFalse();
    }
}
