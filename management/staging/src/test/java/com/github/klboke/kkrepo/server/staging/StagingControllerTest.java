package com.github.klboke.kkrepo.server.staging;

import com.github.klboke.kkrepo.staging.StagingService;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.StagingSessionRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.StagingCredentialService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class StagingControllerTest {
  private final StagingServiceImpl service = mock(StagingServiceImpl.class);
  private final MockMvc mvc = MockMvcBuilders
      .standaloneSetup(new StagingController(service))
      .build();
  private final PermissionSubject alice =
      new PermissionSubject("Local", "alice", Set.of(), null);
  private final AuthenticatedSubject subject =
      new AuthenticatedSubject("Local", "alice", "local", null, alice);

  @Test
  void createsASession() throws Exception {
    when(service.createWithCredential(any(), eq(alice), any())).thenReturn(new StagingService.CreateResult(view(), null));
    String body = mvc.perform(post("/internal/staging/sessions")
            .requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject)
            .contentType(MediaType.APPLICATION_JSON)
            .content("""
                {"name":"release","repositories":["raw-release"],"approvalRequired":true}
                """))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    assertTrue(body.contains("\"release\""));
    assertTrue(body.contains("\"itemCount\":0"));
  }

  @Test
  void returnsAdminMetrics() throws Exception {
    when(service.metrics(alice)).thenReturn(new StagingService.StagingMetrics(
        Map.of(StagingDao.SESSION_OPEN, 2L), Map.of(), Map.of(), Instant.now()));
    String body = mvc.perform(get("/internal/staging/metrics")
            .requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject))
        .andExpect(status().isOk())
        .andReturn().getResponse().getContentAsString();
    assertTrue(body.contains("\"OPEN\":2"));
  }

  @Test
  void requiresAuthentication() throws Exception {
    mvc.perform(get("/internal/staging/sessions"))
        .andExpect(status().isUnauthorized());
  }

  @Test
  void mapsTheSessionLifecycleEndpoints() throws Exception {
    when(service.list(any(), anyInt(), eq(alice))).thenReturn(List.of(view()));
    when(service.get(1L, alice)).thenReturn(view());
    when(service.update(eq(1L), any(), eq(alice), any())).thenReturn(view());
    when(service.close(eq(1L), eq(alice), any())).thenReturn(view());
    when(service.rotateCredential(eq(1L), eq(alice), any()))
        .thenReturn(new StagingCredentialService.IssuedCredential("token-1", 9L));
    when(service.commit(eq(1L), eq(alice), any())).thenReturn(report());
    when(service.rollback(eq(1L), eq(alice), any())).thenReturn(view());
    when(service.cancel(eq(1L), eq(alice), any())).thenReturn(view());
    when(service.items(1L, alice)).thenReturn(List.of());
    when(service.addRepository(eq(1L), eq("raw-release"), eq(alice), any())).thenReturn(view());
    when(service.removeRepository(eq(1L), eq(2L), eq(alice), any())).thenReturn(view());
    when(service.groupChanges(1L, alice)).thenReturn(List.of(groupChange()));
    when(service.addGroupChange(eq(1L), eq(9L), eq(2L), eq("ADD"), eq(0), eq(alice), any()))
        .thenReturn(groupChange());
    when(service.approve(eq(1L), eq(alice), any())).thenReturn(view());
    when(service.compensate(eq(1L), eq(alice), any())).thenReturn(view());
    when(service.preflight(eq(1L), eq(alice), any())).thenReturn(report());
    when(service.promote(eq(1L), eq(alice), any())).thenReturn(report());
    when(service.report(1L, alice)).thenReturn(report());

    for (var request : List.of(
        get("/internal/staging/sessions").param("state", StagingDao.SESSION_OPEN),
        get("/internal/staging/sessions/1"),
        get("/internal/staging/sessions/1/items"),
        get("/internal/staging/sessions/1/groups"),
        get("/internal/staging/sessions/1/report"),
        patch("/internal/staging/sessions/1").contentType(MediaType.APPLICATION_JSON).content("{}"),
        post("/internal/staging/sessions/1/close"),
        post("/internal/staging/sessions/1/credential"),
        post("/internal/staging/sessions/1/commit"),
        post("/internal/staging/sessions/1/rollback"),
        post("/internal/staging/sessions/1/cancel"),
        post("/internal/staging/sessions/1/repositories")
            .contentType(MediaType.APPLICATION_JSON).content("{\"repository\":\"raw-release\"}"),
        delete("/internal/staging/sessions/1/repositories/2"),
        post("/internal/staging/sessions/1/groups/9/members")
            .contentType(MediaType.APPLICATION_JSON)
            .content("{\"memberRepositoryId\":2,\"action\":\"ADD\",\"position\":0}"),
        delete("/internal/staging/sessions/1/groups/5"),
        post("/internal/staging/sessions/1/approve"),
        post("/internal/staging/sessions/1/compensate"),
        post("/internal/staging/sessions/1/preflight"),
        post("/internal/staging/sessions/1/promote"),
        delete("/internal/staging/sessions/1"))) {
      mvc.perform(request.requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject))
          .andExpect(status().is2xxSuccessful());
    }
  }

  @Test
  void rejectsIncompleteRepositoryAndGroupRequests() throws Exception {
    mvc.perform(post("/internal/staging/sessions/1/repositories")
            .requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
    mvc.perform(post("/internal/staging/sessions/1/groups/9/members")
            .requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE, subject)
            .contentType(MediaType.APPLICATION_JSON).content("{}"))
        .andExpect(status().isBadRequest());
  }

  private static StagingService.StagingReport report() {
    return new StagingService.StagingReport(
        true, "a".repeat(64), StagingDao.PROMOTION_PREFLIGHT, List.of(), null);
  }

  private static StagingService.GroupChangeView groupChange() {
    Instant now = Instant.now();
    return new StagingService.GroupChangeView(
        5L, 9L, "raw-group", 2L, "raw-release", StagingDao.GROUP_ADD, 0,
        StagingDao.GROUP_STAGED, now, now);
  }

  private static StagingService.StagingSessionView view() {
    Instant now = Instant.now();
    return new StagingService.StagingSessionView(
        new StagingSessionRecord(
            1L, "release", StagingDao.SESSION_OPEN, 0, "Local", "alice", now, now, null,
            null, now.plusSeconds(3600), null, Map.of("approvalRequired", true)),
        List.of(new StagingService.StagingRepositoryView(1L, "raw-release", "raw")),
        0);
  }
}
