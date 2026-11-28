package com.braify.shared;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.support.service.ErrorReporter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartException;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** Every error must map to a sensible status with the {status, message, timestamp} body — never a stray 500. */
class GlobalExceptionHandlerTest {

    @RestController
    static class Boom {
        @GetMapping("/t/illegal-arg")   void a() { throw new IllegalArgumentException("bad input"); }
        @GetMapping("/t/illegal-state") void b() { throw new IllegalStateException("conflict"); }
        @GetMapping("/t/denied")        void c() { throw new AccessDeniedException("no"); }
        @GetMapping("/t/not-found")     void d() { throw new RuntimeException("Template not found: x"); }
        @GetMapping("/t/runtime")       void e() { throw new RuntimeException("kaboom"); }
        @GetMapping("/t/status")        void f() { throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "slow down"); }
        @GetMapping("/t/multipart")     void g() { throw new MultipartException("Failed to parse multipart servlet request"); }
        @GetMapping("/t/security")      void h() { throw new SecurityException("not yours"); }
        @PostMapping("/t/json")         Map<String, Object> j(@RequestBody Map<String, Object> body) { return body; }
        @GetMapping("/t/param")         String k(@RequestParam String q) { return q; }
        @GetMapping("/t/npe")           void l() { throw new NullPointerException("Cannot invoke \"String.length()\" because \"s\" is null"); }
        @GetMapping("/t/status-500")    void m() { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "PDF generation failed", new IllegalStateException("x")); }
        @GetMapping("/t/checked")       void n() throws Exception { throw new java.io.IOException("disk on fire"); }
    }

    MockMvc mvc;
    ErrorReporter reporter;

    @BeforeEach
    void setUp() {
        reporter = mock(ErrorReporter.class);
        when(reporter.reportRequest(any(), anyInt())).thenReturn("ERR-ABCDEF");
        mvc = MockMvcBuilders.standaloneSetup(new Boom())
                .setControllerAdvice(new GlobalExceptionHandler(mock(AuditLogService.class), reporter))
                .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON))   // as the app's axios client sends
                .build();
    }

    @Test void illegalArgumentIs400() throws Exception {
        mvc.perform(get("/t/illegal-arg")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400)).andExpect(jsonPath("$.message").value("bad input"))
                .andExpect(jsonPath("$.timestamp").exists());
    }
    @Test void illegalStateIs409() throws Exception { mvc.perform(get("/t/illegal-state")).andExpect(status().isConflict()); }
    @Test void accessDeniedIs403() throws Exception { mvc.perform(get("/t/denied")).andExpect(status().isForbidden()); }
    @Test void securityExceptionIs403() throws Exception { mvc.perform(get("/t/security")).andExpect(status().isForbidden()); }
    @Test void notFoundMessageIs404() throws Exception { mvc.perform(get("/t/not-found")).andExpect(status().isNotFound()); }
    @Test void otherRuntimeIs500() throws Exception { mvc.perform(get("/t/runtime")).andExpect(status().isInternalServerError()); }
    @Test void responseStatusKept() throws Exception { mvc.perform(get("/t/status")).andExpect(status().isTooManyRequests()); }
    @Test void brokenMultipartIs400() throws Exception {
        mvc.perform(get("/t/multipart")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("Malformed request body"));
    }
    @Test void malformedJsonIs400() throws Exception {
        mvc.perform(post("/t/json").contentType(MediaType.APPLICATION_JSON).content("{not json"))
                .andExpect(status().isBadRequest());
    }
    @Test void wrongMethodIs405WithAllowHeader() throws Exception {
        mvc.perform(delete("/t/json")).andExpect(status().isMethodNotAllowed()).andExpect(header().exists("Allow"));
    }
    @Test void unsupportedContentTypeIs415() throws Exception {
        mvc.perform(post("/t/json").contentType(MediaType.TEXT_PLAIN).content("x")).andExpect(status().isUnsupportedMediaType());
    }
    @Test void missingParamIs400() throws Exception { mvc.perform(get("/t/param")).andExpect(status().isBadRequest()); }

    // ── Support tickets: only unexpected (5xx) errors are reported, and the user gets the reference ──

    @Test void runtime500KeepsOwnMessageAndAddsReference() throws Exception {
        mvc.perform(get("/t/runtime")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("kaboom. Reference: ERR-ABCDEF"))
                .andExpect(jsonPath("$.reference").value("ERR-ABCDEF"));
        verify(reporter).reportRequest(any(RuntimeException.class), eq(500));
    }

    @Test void internalExceptionTextIsHiddenBehindGenericMessage() throws Exception {
        mvc.perform(get("/t/npe")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(GlobalExceptionHandler.GENERIC_MESSAGE + " Reference: ERR-ABCDEF"));
        mvc.perform(get("/t/checked")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(GlobalExceptionHandler.GENERIC_MESSAGE + " Reference: ERR-ABCDEF"));
        verify(reporter, times(2)).reportRequest(any(), eq(500));
    }

    @Test void responseStatus5xxIsReported() throws Exception {
        mvc.perform(get("/t/status-500")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("PDF generation failed. Reference: ERR-ABCDEF"));
        verify(reporter).reportRequest(any(ResponseStatusException.class), eq(500));
    }

    @Test void noReferenceWhenNothingWasRecorded() throws Exception {
        when(reporter.reportRequest(any(), anyInt())).thenReturn(null);
        mvc.perform(get("/t/runtime")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("kaboom"))
                .andExpect(jsonPath("$.reference").doesNotExist());
    }

    @Test void clientErrorsAreNeverReported() throws Exception {
        mvc.perform(get("/t/illegal-arg"));
        mvc.perform(get("/t/illegal-state"));
        mvc.perform(get("/t/denied"));
        mvc.perform(get("/t/not-found"));
        mvc.perform(get("/t/status"));
        mvc.perform(get("/t/multipart"));
        mvc.perform(get("/t/security"));
        mvc.perform(get("/t/param"));
        mvc.perform(delete("/t/json"));
        verifyNoInteractions(reporter);
    }
}
