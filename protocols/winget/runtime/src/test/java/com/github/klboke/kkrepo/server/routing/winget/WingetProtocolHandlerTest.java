package com.github.klboke.kkrepo.server.routing.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.protocol.winget.WingetVersionSummary;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.winget.WingetSearchCursor;
import com.github.klboke.kkrepo.server.winget.WingetSearchPage;
import com.github.klboke.kkrepo.server.winget.WingetService;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class WingetProtocolHandlerTest {
  private final ObjectMapper mapper = new ObjectMapper();
  private final WingetService service = mock(WingetService.class);
  private final WingetProtocolHandler handler = new WingetProtocolHandler(service, mapper);

  @Test
  void servesInformationWithSupportedVersions() throws Exception {
    var response = handler.handle(request("api/information", HttpMethod.GET, null, null));

    assertEquals(HttpStatus.OK, response.getStatusCode());
    JsonNode body = jsonBody(response);
    assertEquals("kkrepo-winget", body.path("Data").path("SourceIdentifier").asText());
    assertTrue(body.path("Data").path("ServerSupportedVersions").isArray());
    assertTrue(body.path("Data").path("ServerSupportedVersions").toString().contains("1.10.0"));
  }

  @Test
  void servesManifestSearchAndContinuationToken() throws Exception {
    WingetVersionSummary summary = new WingetVersionSummary(
        "1.2.3", "", List.of("Contoso.Tool_8wekyb3d8bbwe"),
        List.of("{PRODUCT-CODE}"), List.of(), List.of());
    com.github.klboke.kkrepo.protocol.winget.WingetPackage pkg =
        new com.github.klboke.kkrepo.protocol.winget.WingetPackage(
            "Contoso.Tool", "Contoso Tool", "Contoso", List.of(summary));
    when(service.search(any(), any(), any(), eq(WingetSearchCursor.START), isNull()))
        .thenReturn(new WingetSearchPage(List.of(pkg), WingetSearchCursor.decode(
            token("o:40"), RepositoryType.HOSTED)));

    var response = handler.handle(request("api/manifestSearch", HttpMethod.POST,
        "{\"Query\":{\"KeyWord\":\"contoso\",\"MatchType\":\"SubstringIgnoreCase\"}}",
        "application/json"));

    assertEquals(HttpStatus.OK, response.getStatusCode());
    JsonNode body = mapper.valueToTree(response.getBody());
    assertEquals("Contoso.Tool", body.path("Data").get(0).path("PackageIdentifier").asText());
    assertNotNull(response.getHeaders().getFirst("ContinuationToken"));
    assertEquals(response.getHeaders().getFirst("ContinuationToken"),
        body.path("ContinuationToken").asText());
  }

  @Test
  void publishesManifestWithCreatedAndLocation() throws Exception {
    WingetManifest manifest = manifest();
    when(service.publish(any(), any())).thenReturn(manifest);

    var response = handler.handle(request("api/packageManifests", HttpMethod.POST,
        manifestBody(), "application/json"));

    assertEquals(HttpStatus.CREATED, response.getStatusCode());
    assertTrue(response.getHeaders().getFirst("Location").endsWith(
        "/repository/winget/api/packageManifests/Contoso.Tool"));
  }

  @Test
  void servesAndFiltersManifest() throws Exception {
    when(service.manifest(any(), eq("Contoso.Tool"), eq("1.2.3"), isNull()))
        .thenReturn(manifest());
    MockHttpServletRequest servlet = new MockHttpServletRequest(HttpMethod.GET.name(),
        "/api/packageManifests/Contoso.Tool");
    // The WinGet client sends the version filter as `Version` (REST 1.10 contract).
    servlet.addParameter("Version", "1.2.3");

    var response = handler.handle(new RepositoryProtocolRequest(
        runtime(), "winget", "api/packageManifests/Contoso.Tool", HttpMethod.GET, servlet, null, null));

    assertEquals(HttpStatus.OK, response.getStatusCode());
    JsonNode body = jsonBody(response);
    assertEquals("Contoso.Tool", body.path("Data").path("PackageIdentifier").asText());
    assertEquals(1, body.path("Data").path("Versions").size());
  }

  @Test
  void rejectsNonJsonPublish() {
    var response = handler.handle(request("api/packageManifests", HttpMethod.POST, "{}",
        "text/plain"));
    assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, response.getStatusCode());
  }

  @Test
  void rejectsWrongMethodWithAllowHeader() {
    var response = handler.handle(request("api/manifestSearch", HttpMethod.GET, null, null));
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
    assertFalse(response.getHeaders().getAllow().isEmpty());
  }

  @Test
  void unknownRouteIsNotFound() {
    var response = handler.handle(request("api/nope", HttpMethod.GET, null, null));
    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
  }

  @Test
  void rejectsMalformedSearchBodiesWithBadRequest() {
    var malformed = handler.handle(request("api/manifestSearch", HttpMethod.POST,
        "{\"MaximumResults\":", "application/json"));

    assertEquals(HttpStatus.BAD_REQUEST, malformed.getStatusCode());
  }

  @Test
  void rejectsAForgedContinuationToken() {
    MockHttpServletRequest servlet = new MockHttpServletRequest(HttpMethod.POST.name(),
        "/api/manifestSearch");
    servlet.setContent("{\"MaximumResults\":10}".getBytes(StandardCharsets.UTF_8));
    servlet.setContentType("application/json");
    servlet.addHeader("ContinuationToken", "not-a-number");

    var response = handler.handle(new RepositoryProtocolRequest(
        runtime(), "winget", "api/manifestSearch", HttpMethod.POST, servlet,
        "application/json", null));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
  }

  @Test
  void offlineRepositoryIsUnavailable() {
    RepositoryRuntime offline = new RepositoryRuntime(
        1L, "winget", RepositoryFormat.WINGET, RepositoryType.HOSTED, "winget-hosted",
        false, 1L, "ALLOW", null, null, true, null, 60, 30, true, null, List.of());

    var response = handler.handle(new RepositoryProtocolRequest(
        offline, "winget", "api/information", HttpMethod.GET,
        new MockHttpServletRequest(HttpMethod.GET.name(), "/api/information"), null, null));

    assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
  }

  @Test
  void unexpectedServiceFailureIsAnInternalError() {
    when(service.search(any(), any(), any(), any(), any()))
        .thenThrow(new IllegalStateException("index unavailable"));

    var response = handler.handle(request("api/manifestSearch", HttpMethod.POST,
        "{\"MaximumResults\":10}", "application/json"));

    assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, response.getStatusCode());
    JsonNode body = mapper.valueToTree(response.getBody());
    assertEquals("InternalError", body.path("code").asText());
  }

  @Test
  void replacesAManifestWithPutAndRejectsMismatchedIdentity() {
    when(service.replace(any(), any())).thenReturn(manifest());

    var replaced = handler.handle(request("api/packageManifests/Contoso.Tool",
        HttpMethod.PUT, manifestBody(), "application/json"));
    assertEquals(HttpStatus.OK, replaced.getStatusCode());

    String otherIdentity = manifestBody().replace("Contoso.Tool", "Fabrikam.Other");
    var mismatched = handler.handle(request("api/packageManifests/Contoso.Tool",
        HttpMethod.PUT, otherIdentity, "application/json"));
    assertEquals(HttpStatus.BAD_REQUEST, mismatched.getStatusCode());
  }

  @Test
  void deletesAVersionAndAnswersNoContent() {
    var response = handler.handle(request("api/packageManifests/Contoso.Tool",
        HttpMethod.DELETE, null, null));

    assertEquals(HttpStatus.NO_CONTENT, response.getStatusCode());
    org.mockito.Mockito.verify(service).delete(any(), eq("Contoso.Tool"), isNull(), isNull());
  }

  @Test
  void packagesEndpointStaysUnsupported() {
    var response = handler.handle(request("api/packages", HttpMethod.GET, null, null));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
  }

  @Test
  void errorsOnHeadCarryNoBody() {
    var response = handler.handle(request("api/manifestSearch", HttpMethod.HEAD, null, null));

    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
    assertEquals(null, response.getBody());
    assertFalse(response.getHeaders().getAllow().isEmpty());
  }

  @Test
  void hostedTokensResumeTheSearchAtTheirOffset() {
    when(service.search(any(), any(), any(), any(), any())).thenReturn(WingetSearchPage.empty());

    assertEquals(HttpStatus.OK, search(RepositoryType.HOSTED, token("o:40")).getStatusCode());

    var cursor = org.mockito.ArgumentCaptor.forClass(WingetSearchCursor.class);
    verify(service).search(any(), any(), any(), cursor.capture(), eq(10));
    assertEquals(new WingetSearchCursor(40, null), cursor.getValue());
  }

  @Test
  void proxyCursorsRoundTripTheOpaqueUpstreamToken() {
    var upstream = new WingetSearchCursor(0, "opaque/+= token");
    when(service.search(any(), any(), any(), any(), any()))
        .thenReturn(new WingetSearchPage(List.of(), upstream))
        .thenReturn(WingetSearchPage.empty());

    var first = search(RepositoryType.PROXY, null);
    JsonNode body = mapper.valueToTree(first.getBody());
    // Upstream tokens have no size limit, so they only travel in the JSON body clients read.
    assertFalse(first.getHeaders().containsHeader("ContinuationToken"));
    var second = search(RepositoryType.PROXY, body.path("ContinuationToken").asText());

    assertTrue(mapper.valueToTree(second.getBody()).path("ContinuationToken").isMissingNode());
    verify(service).search(any(), any(), any(), eq(upstream), eq(10));
  }

  @ParameterizedTest
  @CsvSource({"HOSTED,u:next", "HOSTED,o:x", "HOSTED,40", "PROXY,o:40", "PROXY,u:", "PROXY,'u:a\nX: b'"})
  void rejectsTokensThatTheRepositoryTypeNeverIssues(RepositoryType type, String value) {
    assertEquals(HttpStatus.BAD_REQUEST, search(type, token(value)).getStatusCode());
    verifyNoInteractions(service);
  }

  @Test
  void groupsRejectTokensTheyNeverIssued() {
    assertEquals(HttpStatus.BAD_REQUEST, search(RepositoryType.GROUP, token("o:40")).getStatusCode());
    verifyNoInteractions(service);
  }

  @Test
  void groupsAcceptTheirOwnResumableContinuationTokens() {
    WingetSearchCursor issued = WingetSearchCursor.group("encoded-state");
    when(service.search(any(), any(), any(), any(), any())).thenReturn(WingetSearchPage.empty());

    assertEquals(HttpStatus.OK, search(RepositoryType.GROUP, issued.encode()).getStatusCode());

    var cursor = org.mockito.ArgumentCaptor.forClass(WingetSearchCursor.class);
    verify(service).search(any(), any(), any(), cursor.capture(), eq(10));
    assertEquals("encoded-state", cursor.getValue().groupState());
  }

  @Test
  void deletesRejectAmbiguousOrUnrecognizedSelectorsBeforeMutating() {
    assertEquals(HttpStatus.BAD_REQUEST,
        delete("Contoso.Tool", "Version", "1.0", "PackageVersion", "2.0").getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST,
        delete("Contoso.Tool", "Version", "", null, null).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST,
        delete("Contoso.Tool", "Locale", "en-US", null, null).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST,
        delete("Contoso.Tool", "Channel", "beta", null, null).getStatusCode());
    verifyNoInteractions(service);
  }

  @Test
  void deletesAcceptEitherVersionSpellingAndWholePackageWithoutASelector() {
    assertEquals(HttpStatus.NO_CONTENT,
        delete("Contoso.Tool", "Version", "1.0", null, null).getStatusCode());
    assertEquals(HttpStatus.NO_CONTENT,
        delete("Contoso.Tool", "PackageVersion", "1.0", "Channel", "beta").getStatusCode());
    assertEquals(HttpStatus.NO_CONTENT, delete("Contoso.Tool", null, null, null, null).getStatusCode());

    verify(service).delete(any(), eq("Contoso.Tool"), eq("1.0"), isNull());
    verify(service).delete(any(), eq("Contoso.Tool"), eq("1.0"), eq("beta"));
    verify(service).delete(any(), eq("Contoso.Tool"), isNull(), isNull());
  }

  private org.springframework.http.ResponseEntity<?> delete(
      String identifier, String first, String firstValue, String second, String secondValue) {
    MockHttpServletRequest servlet = new MockHttpServletRequest(
        HttpMethod.DELETE.name(), "/api/packageManifests/" + identifier);
    if (first != null) {
      servlet.addParameter(first, firstValue);
    }
    if (second != null) {
      servlet.addParameter(second, secondValue);
    }
    return handler.handle(new RepositoryProtocolRequest(runtime(), "winget",
        "api/packageManifests/" + identifier, HttpMethod.DELETE, servlet, null, null));
  }

  @ParameterizedTest
  @ValueSource(strings = {"api/packageManifests/%ZZ", "api/packageManifests/%20"})
  void anInvalidIdentifierInThePathIsABadRequest(String path) {
    var response = handler.handle(request(path, HttpMethod.GET, null, null));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    JsonNode body = jsonBody(response);
    assertEquals("InvalidRequest", body.path("code").asText());
  }

  @Test
  void headInformationSendsHeadersWithoutABody() {
    var response = handler.handle(request("api/information", HttpMethod.HEAD, null, null));

    assertEquals(HttpStatus.OK, response.getStatusCode());
    assertEquals(org.springframework.http.MediaType.APPLICATION_JSON,
        response.getHeaders().getContentType());
    assertEquals("no-store", response.getHeaders().getCacheControl());
    assertNull(response.getBody());
  }

  @Test
  void wrongMethodsAdvertiseTheMethodsOfTheRoute() {
    assertEquals(Set.of(HttpMethod.GET, HttpMethod.HEAD), rejectedMethod("api/information", HttpMethod.POST));
    assertEquals(Set.of(HttpMethod.POST), rejectedMethod("api/packageManifests", HttpMethod.GET));
    assertEquals(Set.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT, HttpMethod.DELETE),
        rejectedMethod("api/packageManifests/Contoso.Tool", HttpMethod.POST));
    verifyNoInteractions(service);
  }

  @Test
  void anInterruptedRequestBodyIsABadRequest() {
    MockHttpServletRequest servlet = new MockHttpServletRequest("POST", "/api/packageManifests") {
      @Override
      public jakarta.servlet.ServletInputStream getInputStream() {
        return new org.springframework.mock.web.DelegatingServletInputStream(new java.io.InputStream() {
          @Override
          public int read() throws java.io.IOException {
            throw new java.io.IOException("connection reset");
          }
        });
      }
    };

    var response = handler.handle(new RepositoryProtocolRequest(runtime(), "winget",
        "api/packageManifests", HttpMethod.POST, servlet, "application/json", null));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    verifyNoInteractions(service);
  }

  @Test
  void acceptsJsonMediaTypesWithParametersAndRequiresOne() {
    when(service.publish(any(), any())).thenReturn(manifest());

    for (String type : List.of("application/json; charset=utf-8", "application/vnd.winget+json")) {
      assertEquals(HttpStatus.CREATED, handler.handle(request("api/packageManifests",
          HttpMethod.POST, manifestBody(), type)).getStatusCode(), type);
    }
    assertEquals(HttpStatus.UNSUPPORTED_MEDIA_TYPE, handler.handle(request("api/packageManifests",
        HttpMethod.POST, manifestBody(), null)).getStatusCode());
  }

  @Test
  void longRepositoryNamesKeepTheSourceIdentifierWithinTheContractLimit() {
    var response = handler.handle(new RepositoryProtocolRequest(
        runtime(RepositoryType.HOSTED, "r".repeat(200)), "r", "api/information", HttpMethod.GET,
        new MockHttpServletRequest("GET", "/api/information"), null, null));

    JsonNode body = jsonBody(response);
    assertEquals("kkrepo-" + "r".repeat(121), body.path("Data").path("SourceIdentifier").asText());
  }

  @Test
  void routesCoverEveryRepositoryTypeAndMethod() {
    var routes = handler.routes();

    assertEquals(15, routes.size());
    assertEquals(15, Set.copyOf(routes).size());
  }

  private JsonNode jsonBody(org.springframework.http.ResponseEntity<?> response) {
    Object body = response.getBody();
    if (body instanceof org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody stream) {
      try {
        java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream();
        stream.writeTo(output);
        return mapper.readTree(output.toByteArray());
      } catch (java.io.IOException failure) {
        throw new IllegalStateException(failure);
      }
    }
    return mapper.valueToTree(body);
  }

  private Set<HttpMethod> rejectedMethod(String path, HttpMethod method) {
    var response = handler.handle(request(path, method, "{}", "application/json"));
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
    return response.getHeaders().getAllow();
  }

  private org.springframework.http.ResponseEntity<?> search(RepositoryType type, String token) {
    MockHttpServletRequest servlet = new MockHttpServletRequest("POST", "/api/manifestSearch");
    servlet.setContent("{\"MaximumResults\":10}".getBytes(StandardCharsets.UTF_8));
    if (token != null) {
      servlet.addHeader("ContinuationToken", token);
    }
    return handler.handle(new RepositoryProtocolRequest(runtime(type, "winget"), "winget",
        "api/manifestSearch", HttpMethod.POST, servlet, "application/json", null));
  }

  private static String token(String value) {
    return Base64.getUrlEncoder().withoutPadding()
        .encodeToString(value.getBytes(StandardCharsets.UTF_8));
  }

  private static RepositoryRuntime runtime(RepositoryType type, String name) {
    return new RepositoryRuntime(1L, name, RepositoryFormat.WINGET, type,
        "winget-" + type.name().toLowerCase(), true, 1L, "ALLOW", null, null, true, null,
        60, 30, true, null, List.of());
  }

  private RepositoryProtocolRequest request(
      String path, HttpMethod method, String body, String contentType) {
    MockHttpServletRequest servlet = new MockHttpServletRequest(method.name(), "/" + path);
    if (body != null) {
      servlet.setContent(body.getBytes(StandardCharsets.UTF_8));
    }
    if (contentType != null) {
      servlet.setContentType(contentType);
    }
    return new RepositoryProtocolRequest(
        runtime(), "winget", path, method, servlet, contentType, null);
  }

  private WingetManifest manifest() {
    try {
      return new WingetManifestParser().parse(mapper.readTree(manifestBody()));
    } catch (Exception invalid) {
      throw new IllegalStateException(invalid);
    }
  }

  private String manifestBody() {
    return """
        {"PackageIdentifier":"Contoso.Tool","Versions":[
          {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.2.3",
           "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Contoso Tool",
             "Moniker":"contoso","ShortDescription":"Contoso tool for tests"},
           "Installers":[{"InstallerType":"msi","Architecture":"x64","InstallerUrl":"https://contoso.example/setup.msi","PackageFamilyName":"Contoso.Tool_8wekyb3d8bbwe","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}
        ]}
        """;
  }

  private static RepositoryRuntime runtime() {
    return new RepositoryRuntime(
        1L, "winget", RepositoryFormat.WINGET, RepositoryType.HOSTED, "winget-hosted",
        true, 1L, "ALLOW", null, null, true, null, 60, 30, true, null, List.of());
  }
}
