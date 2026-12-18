package com.github.klboke.kkrepo.server.routing.arch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.server.arch.ArchService;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import java.io.ByteArrayInputStream;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

class ArchProtocolHandlerTest {
  private final ArchService service = mock(ArchService.class);
  private final com.github.klboke.kkrepo.server.runtime.RepositoryWriteTargetResolver groupWriteTarget =
      mock(com.github.klboke.kkrepo.server.runtime.RepositoryWriteTargetResolver.class);
  private final ArchProtocolHandler handler = new ArchProtocolHandler(service);

  {
    handler.setGroupWriteTargetService(groupWriteTarget);
  }

  @Test
  void publishesPackagesWithPut() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    byte[] body = "package".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(service.publish(eq(runtime), eq("demo-1.0.0-1-x86_64.pkg.tar.zst"),
        any(), eq("anonymous"), any())).thenReturn(new ArchService.Published(
            "demo-1.0.0-1-x86_64.pkg.tar.zst"));

    ResponseEntity<?> response = handler.handle(request(runtime, "PUT",
        "demo-1.0.0-1-x86_64.pkg.tar.zst", body));

    assertEquals(201, response.getStatusCode().value());
    assertEquals("demo-1.0.0-1-x86_64.pkg.tar.zst",
        response.getHeaders().getFirst("Location"));
  }

  @Test
  void redirectsGroupWritesToTheConfiguredHostedMember() throws Exception {
    RepositoryRuntime group = runtime(RepositoryType.GROUP);
    RepositoryRuntime hosted = runtime(RepositoryType.HOSTED);
    when(groupWriteTarget.requireWriteTarget(group)).thenReturn(hosted);
    byte[] body = "package".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(service.publish(eq(hosted), eq("demo-1.0.0-1-x86_64.pkg.tar.zst"),
        any(), eq("anonymous"), any()))
        .thenReturn(new ArchService.Published("demo-1.0.0-1-x86_64.pkg.tar.zst"));

    ResponseEntity<?> response = handler.handle(request(group, "PUT",
        "demo-1.0.0-1-x86_64.pkg.tar.zst", body));

    assertEquals(201, response.getStatusCode().value());
    verify(service).publish(eq(hosted), eq("demo-1.0.0-1-x86_64.pkg.tar.zst"),
        any(), eq("anonymous"), any());
  }

  @Test
  void uploadsPackageSignaturesAndServesThePublicKey() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    byte[] signature = "signature".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(service.publishSignature(eq(runtime),
        eq("demo-1.0.0-1-x86_64.pkg.tar.zst.sig"), any(), eq("anonymous"), any()))
        .thenReturn(new ArchService.Published("demo-1.0.0-1-x86_64.pkg.tar.zst.sig"));
    when(service.get(eq(runtime), any(), eq(false))).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(signature), signature.length, "application/pgp-keys", "key",
        null));

    ResponseEntity<?> upload = handler.handle(request(runtime, "PUT",
        "demo-1.0.0-1-x86_64.pkg.tar.zst.sig", signature));
    assertEquals(201, upload.getStatusCode().value());

    ResponseEntity<?> key = handler.handle(request(runtime, "GET", "public-key", null));
    assertEquals(200, key.getStatusCode().value());
    assertEquals("application/pgp-keys", key.getHeaders().getContentType().toString());
  }

  @Test
  void servesGeneratedDatabasesAndPackages() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    byte[] body = "db".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    when(service.get(eq(runtime), any(), eq(false))).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(body), body.length, "application/gzip", "etag", null));

    ResponseEntity<?> response = handler.handle(request(runtime, "GET", "core.db", null));

    assertEquals(200, response.getStatusCode().value());
    verify(service).get(eq(runtime), any(), eq(false));
  }

  @Test
  void rejectsPostAndDatabaseWrites() {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> handler.handle(request(runtime, "PUT", "core.db", new byte[0])));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> handler.handle(request(runtime, "PUT", "core.db.sig", new byte[0])));
  }

  @Test
  void malformedPathsBecomeProtocolBadRequests() {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> handler.handle(request(runtime, "GET", "bad%2Fpath", null)));
  }

  @Test
  void exposesRoutesForEveryRepositoryTypeAndMethod() {
    assertEquals(RepositoryType.values().length * 5, handler.routes().size());
  }

  @Test
  void rejectsWritesOnNonHostedRepositoriesAndUnsupportedPaths() {
    byte[] body = new byte[] {1};
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime(RepositoryType.PROXY), "PUT",
            "demo-1.0.0-1-x86_64.pkg.tar.zst", body)));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.BadRequestException.class,
        () -> handler.handle(request(runtime(RepositoryType.HOSTED), "PUT", "public-key",
            body)));
  }

  @Test
  void handlesDeletesHeadsAndRejectsPosts() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    when(service.delete(eq(runtime), any(), eq(true))).thenReturn(
        RepositoryResponse.noBody(204));

    assertEquals(204, handler.handle(request(runtime, "DELETE",
        "demo-1.0.0-1-x86_64.pkg.tar.zst", null)).getStatusCode().value());

    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, "POST", "core.db", new byte[0])));

    when(service.get(eq(runtime), any(), eq(true))).thenReturn(
        RepositoryResponse.noBody(200));
    assertEquals(200, handler.handle(request(runtime, "HEAD", "core.db", null))
        .getStatusCode().value());
  }

  @Test
  void passesThroughProtocolExceptions() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    when(service.get(eq(runtime), any(), eq(false))).thenThrow(
        new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException(
            "missing"));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.NotFoundException.class,
        () -> handler.handle(request(runtime, "GET", "missing", null)));

    when(service.get(eq(runtime), any(), eq(false))).thenThrow(
        new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed(
            "nope"));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.MethodNotAllowed.class,
        () -> handler.handle(request(runtime, "GET", "missing", null)));

    when(service.get(eq(runtime), any(), eq(false))).thenThrow(
        new com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied(
            "denied"));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.github.klboke.kkrepo.server.runtime.RepositoryExceptions.WritePolicyDenied.class,
        () -> handler.handle(request(runtime, "GET", "missing", null)));
  }

  @Test
  void servesConditionalStreamingAndRawContentTypeResponses() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    byte[] body = new byte[] {1, 2, 3};
    when(service.get(eq(runtime), any(), eq(false))).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(body), body.length, "text/plain", "etag", null));

    MockHttpServletRequest conditional =
        new MockHttpServletRequest("GET", "/repository/demo/core.db");
    conditional.addHeader("If-None-Match", "etag");
    ResponseEntity<?> notModified = handler.handle(new RepositoryProtocolRequest(
        runtime, runtime.name(), "core.db", HttpMethod.GET, conditional, null, null));
    assertEquals(304, notModified.getStatusCode().value());

    when(service.get(eq(runtime), any(), eq(false))).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(body), body.length, "text/plain", "etag", null));
    ResponseEntity<?> ok = handler.handle(request(runtime, "GET", "core.db", null));
    assertEquals(200, ok.getStatusCode().value());
    java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
    ((org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody) ok.getBody())
        .writeTo(output);
    org.junit.jupiter.api.Assertions.assertArrayEquals(body, output.toByteArray());

    when(service.get(eq(runtime), any(), eq(false))).thenReturn(RepositoryResponse.ok(
        new ByteArrayInputStream(body), body.length, "not a media type;", "etag", null));
    ResponseEntity<?> rawContentType =
        handler.handle(request(runtime, "GET", "core.db", null));
    assertEquals("not a media type;",
        rawContentType.getHeaders().getFirst("Content-Type"));
  }

  @Test
  void resolvesTheAuthenticatedActorForWrites() throws Exception {
    RepositoryRuntime runtime = runtime(RepositoryType.HOSTED);
    MockHttpServletRequest servlet = new MockHttpServletRequest(
        "PUT", "/repository/demo/demo-1.0.0-1-x86_64.pkg.tar.zst");
    servlet.setContent(new byte[] {1});
    servlet.setAttribute(
        com.github.klboke.kkrepo.server.security.AuthenticatedSubject.REQUEST_ATTRIBUTE,
        new com.github.klboke.kkrepo.server.security.AuthenticatedSubject(
            "test", "alice", null, null, null));
    when(service.publish(eq(runtime), eq("demo-1.0.0-1-x86_64.pkg.tar.zst"), any(),
        eq("alice"), any())).thenReturn(
            new ArchService.Published("demo-1.0.0-1-x86_64.pkg.tar.zst"));

    ResponseEntity<?> response = handler.handle(new RepositoryProtocolRequest(
        runtime, runtime.name(), "demo-1.0.0-1-x86_64.pkg.tar.zst", HttpMethod.PUT, servlet,
        null, null));

    assertEquals(201, response.getStatusCode().value());
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(
        1L, "demo", RepositoryFormat.ARCH, type, "arch-" + type.name().toLowerCase(),
        true, 1L, type == RepositoryType.HOSTED ? "ALLOW" : null, null, null, true,
        type == RepositoryType.PROXY ? "https://geo.mirror.pkgbuild.com/" : null,
        60, 30, true, null, List.of());
  }

  private static RepositoryProtocolRequest request(
      RepositoryRuntime runtime, String method, String path, byte[] content) {
    MockHttpServletRequest servlet = new MockHttpServletRequest(method, "/repository/demo/" + path);
    if (content != null) servlet.setContent(content);
    return new RepositoryProtocolRequest(
        runtime, runtime.name(), path, HttpMethod.valueOf(method), servlet, null, null);
  }
}
