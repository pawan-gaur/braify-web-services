package com.braify.feature.support.service;

import com.braify.feature.audit.service.AuditLogService;
import com.braify.feature.support.model.SupportTicket;
import com.braify.feature.support.model.SupportTicketOccurrence.ActorType;
import com.braify.feature.user.model.AppUser;
import com.braify.security.ApiKeyPrincipal;
import com.braify.security.UserDetailsImpl;
import com.braify.shared.GlobalExceptionHandler;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ErrorReporterTest {

    @RestController
    @Tag(name = "E-Sign — Creator")
    static class Docs {
        @Operation(summary = "Send document")
        @PostMapping("/api/esign/documents/{id}/send") void send(@PathVariable String id) { throw new NullPointerException("x"); }
        @GetMapping("/api/orgs/{orgId}/files/{fileId}") void file(@PathVariable String orgId, @PathVariable String fileId) { throw new IllegalStateException("conflict"); }
        @GetMapping("/api/orgs/{orgId}/boom") void orgBoom(@PathVariable String orgId) { throw new RuntimeException("boom"); }
        @GetMapping("/api/broken-pipe") void pipe() throws IOException { throw new IOException("Broken pipe"); }
    }

    @RestController
    static class ESignClientController {
        @PostMapping("/api/esign/sign/{token}/submit") void submit(@PathVariable String token) { throw new RuntimeException("db down"); }
    }

    SupportTicketRecorder recorder;
    ErrorReporter reporter;
    MockMvc mvc;

    @BeforeEach
    void setUp() {
        recorder = mock(SupportTicketRecorder.class);
        reporter = new ErrorReporter(recorder);
        mvc = MockMvcBuilders.standaloneSetup(new Docs(), new ESignClientController())
                .setControllerAdvice(new GlobalExceptionHandler(mock(AuditLogService.class), reporter))
                .defaultRequest(get("/").accept(MediaType.APPLICATION_JSON)).build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        reporter.shutdown();
    }

    ErrorEvent recorded() {
        ArgumentCaptor<ErrorEvent> c = ArgumentCaptor.forClass(ErrorEvent.class);
        verify(recorder, timeout(2000)).record(c.capture());
        return c.getValue();
    }

    @Test void capturesUserFeatureEndpointAndReference() throws Exception {
        AppUser u = AppUser.builder().id("u1").email("jane@acme.com").firstName("Jane").lastName("Doe")
                .role(AppUser.Role.ADMIN).organizationId("org1").build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new UserDetailsImpl(u), null, List.of()));

        String body = mvc.perform(post("/api/esign/documents/65f1a2b3c4d5e6f7a8b9c0d1/send"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.reference").exists())
                .andReturn().getResponse().getContentAsString();

        ErrorEvent e = recorded();
        assertThat(body).contains(e.reference()).doesNotContain("NullPointerException");
        assertThat(e.reference()).matches(ErrorDetails.REFERENCE.pattern());
        assertThat(e.kind()).isEqualTo(SupportTicket.Kind.REQUEST);
        assertThat(e.httpMethod()).isEqualTo("POST");
        assertThat(e.endpoint()).isEqualTo("/api/esign/documents/{id}/send");   // pattern, never the raw id
        assertThat(e.feature()).isEqualTo("E-Sign — Creator › Send document");
        assertThat(e.httpStatus()).isEqualTo(500);
        assertThat(e.actorType()).isEqualTo(ActorType.USER);
        assertThat(e.userEmail()).isEqualTo("jane@acme.com");
        assertThat(e.userName()).isEqualTo("Jane Doe");
        assertThat(e.role()).isEqualTo("ADMIN");
        assertThat(e.orgId()).isEqualTo("org1");
    }

    @Test void signingLinkCarriesTheTokenOnlyInMemoryAndAnonymousOtherwise() throws Exception {
        mvc.perform(post("/api/esign/sign/eyJhbGciOiJIUzI1NiJ9.e30.sig/submit")).andExpect(status().isInternalServerError());
        ErrorEvent e = recorded();
        assertThat(e.actorType()).isEqualTo(ActorType.SIGNER);
        assertThat(e.signingToken()).isEqualTo("eyJhbGciOiJIUzI1NiJ9.e30.sig");
        assertThat(e.endpoint()).isEqualTo("/api/esign/sign/{token}/submit");
        assertThat(e.area()).isEqualTo("E sign client");   // no @Tag → readable class name
        assertThat(e.action()).isEqualTo("Submit");
    }

    @Test void apiKeyCallerAndPathOrg() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new ApiKeyPrincipal("org9", "k1", "brfy_ab12", Set.of()), null, List.of()));
        mvc.perform(get("/api/orgs/org9/boom")).andExpect(status().isInternalServerError());
        ErrorEvent e = recorded();
        assertThat(e.actorType()).isEqualTo(ActorType.API_KEY);
        assertThat(e.apiKeyId()).isEqualTo("k1");
        assertThat(e.orgId()).isEqualTo("org9");
    }

    @Test void platformAdminInsideAnOrgIsAttributedToThatOrg() throws Exception {
        AppUser pa = AppUser.builder().id("pa").email("pa@braify.io").role(AppUser.Role.PLATFORM_ADMIN).build();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(new UserDetailsImpl(pa), null, List.of()));
        mvc.perform(get("/api/orgs/orgX/boom")).andExpect(status().isInternalServerError());
        assertThat(recorded().orgId()).isEqualTo("orgX");
    }

    @Test void clientErrorsAndDisconnectsAreNotRecorded() throws Exception {
        mvc.perform(get("/api/orgs/o/files/f")).andExpect(status().isConflict());
        mvc.perform(get("/api/broken-pipe")).andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.reference").doesNotExist());
        verify(recorder, after(300).never()).record(any());
    }

    @Test void jobsAreRecordedAsSystem() {
        reporter.reportJob("E-sign reminders", new RuntimeException("x"), "org1");
        ErrorEvent e = recorded();
        assertThat(e.kind()).isEqualTo(SupportTicket.Kind.JOB);
        assertThat(e.actorType()).isEqualTo(ActorType.SYSTEM);
        assertThat(e.feature()).isEqualTo("Background job › E-sign reminders");
        assertThat(e.orgId()).isEqualTo("org1");
    }

    @Test void recorderFailureNeverEscapes() {
        doThrow(new RuntimeException("mongo down")).when(recorder).record(any());
        reporter.reportJob("x", new RuntimeException("y"));
        verify(recorder, timeout(2000)).record(any());
        assertThat(reporter.reportRequest(null, 500)).isNull();
    }
}
