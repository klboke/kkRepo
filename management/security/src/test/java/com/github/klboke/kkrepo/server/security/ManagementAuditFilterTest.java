package com.github.klboke.kkrepo.server.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao.AuditLogRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ManagementAuditFilterTest {

  @ParameterizedTest
  @CsvSource({
      "10.0.0.0/16, 10.0.12.34, 203.0.113.7",
      "10.0.0.0/16, 10.1.0.1, 10.1.0.1",
      "2001:db8::/32, 2001:db8::1, 203.0.113.7",
      "2001:db8::/32, 2001:db9::1, 2001:db9::1"
  })
  void cidrTrustControlsAuditedClientAddress(String trustedProxies, String remote, String expected) throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    MockHttpServletRequest request = new MockHttpServletRequest("POST", "/internal/security/users");
    request.setRemoteAddr(remote);
    request.addHeader("X-Forwarded-For", "198.51.100.99, 203.0.113.7");

    filter(auditDao, trustedProxies, false).doFilter(request, new MockHttpServletResponse(), (req, resp) -> {});

    ArgumentCaptor<AuditLogRecord> record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals(expected, record.getValue().remoteAddr());
  }

  @ParameterizedTest
  @CsvSource({"POST, /service/rest/v1/repositories/npm/hosted", "DELETE, /service/rest/v1/blobstores/test"})
  void auditsNexusManagementWrites(String method, String path) throws Exception {
    var dao = mock(SecurityAuditDao.class);
    var request = new MockHttpServletRequest(method, path);
    filter(dao, "", false).doFilter(request, new MockHttpServletResponse(), (req, resp) -> {});
    var record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(dao).insert(record.capture());
    assertEquals(path, record.getValue().path());
    assertEquals(method, record.getValue().method());
  }

  @Test
  void successfulMutationRecordsActorPermissionContextPathAndTrustedClientAddress() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "127.0.0.1", false);
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/kkrepo/internal/security/users");
    request.setContextPath("/kkrepo");
    request.setRemoteAddr("127.0.0.1");
    request.addHeader("X-Forwarded-For", "198.51.100.99, 203.0.113.7");
    request.setAttribute(
        AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("api_key", "alice", "local", 33L, null));
    request.setAttribute(SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE, "security:user:update");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, (req, resp) -> ((HttpServletResponse) resp).setStatus(201));

    ArgumentCaptor<AuditLogRecord> record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals("api_key", record.getValue().actorSource());
    assertEquals("alice", record.getValue().actorUserId());
    assertEquals("local", record.getValue().actorRealmId());
    assertEquals(33L, record.getValue().actorApiKeyId());
    assertEquals("203.0.113.7", record.getValue().remoteAddr());
    assertEquals("POST", record.getValue().method());
    assertEquals("/internal/security/users", record.getValue().path());
    assertEquals("security:user:update", record.getValue().permission());
    assertEquals(201, record.getValue().status());
    assertEquals("SUCCESS", record.getValue().outcome());
    assertTrue(record.getValue().details().isEmpty());
  }

  @Test
  void directoryMutationRecordsTrustedScopeAndCount() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    var request = new MockHttpServletRequest("POST", "/internal/browse/hosted/directory-deletion");
    filter(auditDao, "", false).doFilter(request, new MockHttpServletResponse(), (req, resp) ->
        req.setAttribute(ManagementAuditFilter.OPERATION_DETAILS_ATTRIBUTE, java.util.Map.of(
            "operation", "browse.directory.delete", "repository", "hosted", "path", "release", "deletedAssets", 2)));
    var record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals("SUCCESS", record.getValue().outcome());
    assertEquals("release", record.getValue().details().get("path"));
    assertEquals(2, record.getValue().details().get("deletedAssets"));
  }

  @Test
  void readAndNonManagementRequestsAreNotAudited() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "", false);

    filter.doFilter(
        new MockHttpServletRequest("GET", "/internal/security/users"),
        new MockHttpServletResponse(),
        (req, resp) -> {
        });
    filter.doFilter(
        new MockHttpServletRequest("POST", "/repository/maven-releases/a.jar"),
        new MockHttpServletResponse(),
        (req, resp) -> {
        });

    verify(auditDao, never()).insert(any());
  }

  @Test
  void nexusAssetDeleteIsAudited() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "", false);
    MockHttpServletRequest request =
        new MockHttpServletRequest("DELETE", "/service/rest/v1/assets/opaque-id");
    request.setAttribute(
        SecurityManagementFilter.REQUESTED_PERMISSION_ATTRIBUTE,
        "nexus:repository-view:raw:raw-hosted:delete");

    filter.doFilter(
        request,
        new MockHttpServletResponse(),
        (req, resp) -> ((HttpServletResponse) resp).setStatus(204));

    ArgumentCaptor<AuditLogRecord> record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals("DELETE", record.getValue().method());
    assertEquals("/service/rest/v1/assets/opaque-id", record.getValue().path());
    assertEquals("nexus:repository-view:raw:raw-hosted:delete", record.getValue().permission());
    assertEquals(204, record.getValue().status());
  }

  @Test
  void swiftRegistryPublishRecordsCoordinateAndOutcome() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "", false);
    MockHttpServletRequest request =
        new MockHttpServletRequest("PUT", "/repository/swift-hosted/Acme/Demo/1.2.3");
    request.setRemoteAddr("192.0.2.10");
    request.setAttribute(
        AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new AuthenticatedSubject("api_key", "publisher", "local", 44L, null));
    request.setAttribute(
        RepositorySecurityFilter.REPOSITORY_RECORD_ATTRIBUTE,
        new RepositoryRecord(
            7L, "swift-hosted", RepositoryFormat.SWIFT, RepositoryType.HOSTED,
            "swift-hosted", true, 1L, null, null, "RELEASE", "STRICT",
            "ALLOW_ONCE", true, java.util.Map.of()));

    filter.doFilter(
        request,
        new MockHttpServletResponse(),
        (req, resp) -> ((HttpServletResponse) resp).setStatus(201));

    ArgumentCaptor<AuditLogRecord> record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals("publisher", record.getValue().actorUserId());
    assertEquals("PUT", record.getValue().method());
    assertEquals(201, record.getValue().status());
    assertEquals("SUCCESS", record.getValue().outcome());
    assertEquals("swift", record.getValue().details().get("format"));
    assertEquals("swift-hosted", record.getValue().details().get("repository"));
    assertEquals("publish", record.getValue().details().get("operation"));
    assertEquals("Acme.Demo@1.2.3", record.getValue().details().get("coordinate"));
  }

  @Test
  void sendErrorAndThrownFailureAreRecordedAsFailures() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "", false);
    MockHttpServletRequest rejected =
        new MockHttpServletRequest("DELETE", "/service/rest/v1/security/users/alice");
    rejected.setRemoteAddr("198.51.100.5");

    filter.doFilter(
        rejected,
        new MockHttpServletResponse(),
        (req, resp) -> ((HttpServletResponse) resp).sendError(403, "denied"));

    MockHttpServletRequest failed =
        new MockHttpServletRequest("POST", "/internal/repositories");
    failed.setRemoteAddr("198.51.100.6");
    IllegalStateException failure = new IllegalStateException("database unavailable");
    assertThrows(IllegalStateException.class, () ->
        filter.doFilter(failed, new MockHttpServletResponse(), (req, resp) -> {
          throw failure;
        }));

    ArgumentCaptor<AuditLogRecord> records = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao, org.mockito.Mockito.times(2)).insert(records.capture());
    assertEquals(403, records.getAllValues().get(0).status());
    assertEquals("FAILURE", records.getAllValues().get(0).outcome());
    assertTrue(records.getAllValues().get(0).details().isEmpty());
    assertEquals(200, records.getAllValues().get(1).status());
    assertEquals("FAILURE", records.getAllValues().get(1).outcome());
    assertEquals("IllegalStateException", records.getAllValues().get(1).details().get("error"));
  }

  @Test
  void auditPersistenceFailureDoesNotChangeManagementResponse() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    doThrow(new IllegalStateException("audit unavailable")).when(auditDao).insert(any());
    ManagementAuditFilter filter = filter(auditDao, "", true);
    MockHttpServletRequest request =
        new MockHttpServletRequest("POST", "/service/extdirect");
    MockHttpServletResponse response = new MockHttpServletResponse();

    filter.doFilter(request, response, (req, resp) -> ((HttpServletResponse) resp).setStatus(204));

    assertEquals(204, response.getStatus());
    verify(auditDao).insert(any());
  }

  @Test
  void servletFailureIsRethrownAfterAudit() throws Exception {
    SecurityAuditDao auditDao = mock(SecurityAuditDao.class);
    ManagementAuditFilter filter = filter(auditDao, "", false);
    MockHttpServletRequest request =
        new MockHttpServletRequest("PATCH", "/internal/security/roles/admin");
    ServletException failure = new ServletException("role update failed");

    assertThrows(ServletException.class, () ->
        filter.doFilter(request, new MockHttpServletResponse(), (req, resp) -> {
          throw failure;
        }));

    ArgumentCaptor<AuditLogRecord> record = ArgumentCaptor.forClass(AuditLogRecord.class);
    verify(auditDao).insert(record.capture());
    assertEquals("ServletException", record.getValue().details().get("error"));
  }

  private static ManagementAuditFilter filter(
      SecurityAuditDao auditDao,
      String trustedProxies,
      boolean legacyUiEnabled) {
    return new ManagementAuditFilter(
        auditDao,
        new ForwardedHeaderPolicy(trustedProxies),
        new NexusLegacyUiCompatibility(legacyUiEnabled));
  }
}
