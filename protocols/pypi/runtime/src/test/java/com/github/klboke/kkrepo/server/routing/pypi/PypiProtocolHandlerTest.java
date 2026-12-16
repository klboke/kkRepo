package com.github.klboke.kkrepo.server.routing.pypi;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.server.pypi.PypiGroupService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryDirectoryListing;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockPart;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

class PypiProtocolHandlerTest {
  private final PypiHostedService hosted = mock(PypiHostedService.class);
  private final PypiProxyService proxy = mock(PypiProxyService.class);
  private final PypiGroupService group = mock(PypiGroupService.class);
  private final RepositoryDirectoryListing listing = mock(RepositoryDirectoryListing.class);
  private final PypiProtocolHandler handler = new PypiProtocolHandler(hosted, proxy, group, listing,
      new RepositoryRouteSupport(new ForwardedHeaderPolicy(""), null));
  private final RepositoryRuntime local = runtime(RepositoryType.HOSTED);

  @Test
  void uploadsRepeatedMetadataAndSignatureWithOriginalFileDetails(@TempDir Path temp) throws Exception {
    var request = uploadRequest();
    request.setAttribute(ClientAddress.ATTRIBUTE, "192.0.2.2");
    request.addParameter("classifiers", "first", "second");
    byte[] bytes = {1, 2, 3};
    var file = new MockPart("content", "project.whl", bytes);
    file.getHeaders().setContentType(MediaType.APPLICATION_OCTET_STREAM);
    request.addPart(file);
    request.addPart(new MockPart("gpg_signature", "project.whl.asc", new byte[] {4}));
    when(hosted.upload(eq(local), eq(Map.of("classifiers", "first\nsecond")), any(), any(),
        eq("anonymous"), eq("192.0.2.2"))).thenAnswer(call -> {
          MultipartFile content = call.getArgument(2);
          assertEquals("content", content.getName());
          assertEquals("project.whl", content.getOriginalFilename());
          assertEquals("application/octet-stream", content.getContentType());
          assertFalse(content.isEmpty());
          assertEquals(bytes.length, content.getSize());
          assertArrayEquals(bytes, content.getBytes());
          try (var in = content.getInputStream()) {
            assertArrayEquals(bytes, in.readAllBytes());
          }
          Path dest = temp.resolve("project.whl");
          content.transferTo(dest.toFile());
          assertArrayEquals(bytes, Files.readAllBytes(dest));
          MultipartFile signature = call.getArgument(3);
          assertArrayEquals(new byte[] {4}, signature.getBytes());
          return RepositoryResponse.created();
        });
    assertEquals(201, handle(local, request).getStatusCode().value());
  }

  @Test
  void rejectsInvalidUploadsBeforeCallingTheService() {
    var request = uploadRequest();
    assertThrows(PypiExceptions.MethodNotAllowed.class, () -> handle(runtime(RepositoryType.PROXY), request));
    assertThrows(PypiExceptions.MethodNotAllowed.class, () -> handle(local, request("POST", "project")));
    assertThrows(RepositoryExceptions.MethodNotAllowed.class, () -> handle(local, request("PUT", "")));
    assertThrows(PypiExceptions.BadRequestException.class, () -> handle(local, request));
    request.setContentType("multipart/form-data");
    assertThrows(PypiExceptions.BadRequestException.class, () -> handle(local, request));
    assertThrows(PypiExceptions.BadRequestException.class, () -> handle(local, request("POST", "")));
    var broken = new MockHttpServletRequest("POST", "/repository/repo/") {
      @Override public Collection<Part> getParts() throws ServletException {
        throw new ServletException("malformed");
      }
    };
    broken.setContentType(uploadRequest().getContentType());
    assertThrows(PypiExceptions.BadRequestException.class, () -> handle(local, broken));
    verifyNoInteractions(hosted, proxy, group);
  }

  @Test
  void translatesReadFailuresOnUnsignedUploads() throws Exception {
    var request = uploadRequest();
    request.addPart(new MockPart("content", "project.whl", new byte[] {1}));
    when(hosted.upload(eq(local), anyMap(), any(), isNull(), anyString(), anyString()))
        .thenThrow(new IOException("interrupted"));
    var error = assertThrows(PypiExceptions.BadRequestException.class, () -> handle(local, request));
    assertTrue(error.getMessage().contains("interrupted"));
  }

  @Test
  void listingsUseTheTrimmedPathAndReportUtf8LengthOnHead() throws Exception {
    String html = "<a>包</a>";
    when(listing.render("repo", "packages")).thenReturn(Optional.of(html));
    var get = request("GET", "packages///");
    get.addHeader("Range", "bytes=0-1");
    assertEquals(html, body(handle(local, get)));
    var head = handle(local, request("HEAD", "packages/"));
    assertEquals(html.getBytes(StandardCharsets.UTF_8).length, head.getHeaders().getContentLength());
    assertNull(head.getBody());
    assertThrows(PypiExceptions.PypiNotFoundException.class, () -> handle(local, request("GET", "missing/")));
    verifyNoInteractions(hosted, proxy, group);
  }

  @Test
  void rangesApplyToPackagesOnlyAndValidatorsDoNotOpenLazyBodies() throws Exception {
    var request = request("GET", "demo%2B1.whl");
    request.addHeader("Range", "bytes=1-2");
    when(hosted.getPackage(local, "demo+1.whl", false)).thenReturn(RepositoryResponse.ok(
        () -> new ByteArrayInputStream(new byte[] {65, 66, 67}), 3, "application/octet-stream", null, null));
    var result = handle(local, request);
    assertEquals(206, result.getStatusCode().value());
    assertEquals("bytes 1-2/3", result.getHeaders().getFirst("Content-Range"));
    assertEquals("BC", body(result));

    var remote = runtime(RepositoryType.PROXY);
    var head = request("HEAD", "demo%252B1.whl");
    head.setAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH, "demo%2B1.whl");
    when(proxy.getPackage(remote, "demo%2B1.whl", true)).thenReturn(RepositoryResponse.noBody(200));
    assertNull(handle(remote, head).getBody());

    var combined = runtime(RepositoryType.GROUP);
    var conditional = request("GET", "demo.whl");
    conditional.addHeader("If-None-Match", "\"v1\"");
    when(group.getPackage(combined, "demo.whl", false)).thenReturn(RepositoryResponse.ok(
        () -> fail("unexpected body read"), 3, "application/octet-stream", "v1", null));
    assertEquals(304, handle(combined, conditional).getStatusCode().value());
  }

  private static String body(ResponseEntity<?> response) throws IOException {
    var bytes = new ByteArrayOutputStream();
    assertInstanceOf(StreamingResponseBody.class, response.getBody()).writeTo(bytes);
    return bytes.toString(StandardCharsets.UTF_8);
  }

  private ResponseEntity<?> handle(RepositoryRuntime runtime, MockHttpServletRequest request) {
    return handler.handle(new RepositoryProtocolRequest(runtime, "repo",
        request.getRequestURI().substring("/repository/repo/".length()), HttpMethod.valueOf(request.getMethod()),
        request, request.getContentType(), null));
  }

  private static MockHttpServletRequest uploadRequest() {
    var request = request("POST", "");
    request.setContentType("multipart/form-data; boundary=test");
    return request;
  }

  private static MockHttpServletRequest request(String method, String path) {
    return new MockHttpServletRequest(method, "/repository/repo/" + path);
  }

  private static RepositoryRuntime runtime(RepositoryType type) {
    return new RepositoryRuntime(1L, "repo", RepositoryFormat.PYPI, type, "pypi", true,
        1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  }
}
