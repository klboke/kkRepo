package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.cargo.CargoErrorAdvice;
import com.github.klboke.kkrepo.server.cargo.CargoExceptions;
import com.github.klboke.kkrepo.protocol.pub.PubContentTypes;
import com.github.klboke.kkrepo.server.composer.ComposerErrorAdvice;
import com.github.klboke.kkrepo.server.composer.ComposerExceptions;
import com.github.klboke.kkrepo.server.npm.NpmErrorAdvice;
import com.github.klboke.kkrepo.server.npm.NpmExceptions;
import com.github.klboke.kkrepo.server.pub.PubErrorAdvice;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.releaseage.ReleaseAgeDeniedException;
import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class RepositoryErrorAdviceTest {

  @ParameterizedTest
  @ValueSource(strings = {"*/*", "application/problem+json,*/*", "application/problem+json"})
  void missingMavenContentKeepsPlainJsonWhenClientAcceptsProblemDetails(String accept)
      throws Exception {
    var dispatcher = mock(RepositoryProtocolDispatcher.class);
    var mvc = MockMvcBuilders.standaloneSetup(new RepositoryProtocolController(dispatcher))
        .setControllerAdvice(new RepositoryErrorAdvice())
        .build();
    for (String path : java.util.List.of(
        "com/acme/demo/maven-metadata.xml",
        "com/acme/demo/1.0-SNAPSHOT/maven-metadata.xml",
        "com/acme/demo/1.0/demo-1.0.jar")) {
      doThrow(new RepositoryExceptions.NotFoundException(path)).when(dispatcher)
          .dispatchRead(eq("releases"), any(), eq(HttpMethod.GET));

      var response = mvc.perform(get("/repository/releases/" + path)
          .header(HttpHeaders.ACCEPT, accept)).andReturn().getResponse();
      assertEquals(404, response.getStatus());
      assertEquals(MediaType.APPLICATION_JSON_VALUE, response.getContentType());
      var body = new ObjectMapper().readTree(response.getContentAsByteArray());
      assertEquals(404, body.path("status").asInt());
      assertEquals("Not Found", body.path("error").asText());
      assertEquals(path, body.path("message").asText());
    }
  }

  @Test
  void dispatcherFailuresKeepTheirProtocolSpecificHttpContracts() throws Exception {
    var dispatcher = mock(RepositoryProtocolDispatcher.class);
    var mvc = MockMvcBuilders.standaloneSetup(new RepositoryProtocolController(dispatcher))
        .setControllerAdvice(new RepositoryErrorAdvice(), new ComposerErrorAdvice(),
            new NpmErrorAdvice(), new CargoErrorAdvice(), new PubErrorAdvice())
        .build();
    var json = new ObjectMapper();
    doThrow(new ComposerExceptions.BadRequestException("invalid"))
        .doThrow(new NpmExceptions.ReleaseAgeDenied("quarantined"))
        .doThrow(new CargoExceptions.CargoIndexNotFoundException("missing"))
        .doThrow(new PubExceptions.BadRequestException("invalid"))
        .when(dispatcher).dispatchRead(eq("packages"), any(), eq(HttpMethod.GET));
    var composer = mvc.perform(get("/repository/packages/index")).andReturn().getResponse();
    assertEquals(400, composer.getStatus());
    assertEquals(MediaType.APPLICATION_JSON_VALUE, composer.getContentType());
    assertEquals("invalid", json.readTree(composer.getContentAsByteArray()).path("message").asText());
    var npm = mvc.perform(get("/repository/packages/index")).andReturn().getResponse();
    assertEquals(404, npm.getStatus());
    assertEquals("no-store", npm.getHeader(HttpHeaders.CACHE_CONTROL));
    assertEquals("quarantined", json.readTree(npm.getContentAsByteArray()).path("error").asText());
    var cargo = mvc.perform(get("/repository/packages/index")).andReturn().getResponse();
    assertEquals(404, cargo.getStatus());
    assertEquals(0, cargo.getContentAsByteArray().length);
    var pub = mvc.perform(get("/repository/packages/index")).andReturn().getResponse();
    assertEquals(400, pub.getStatus());
    assertEquals(PubContentTypes.JSON, pub.getContentType());
    assertEquals("bad_request", json.readTree(pub.getContentAsByteArray()).at("/error/code").asText());
  }

  @ParameterizedTest
  @MethodSource("httpErrors")
  void mapsFailuresThroughTheMatchingAdvice(
      RuntimeException failure, int status, String pointer, String expected) throws Exception {
    var dispatcher = mock(RepositoryProtocolDispatcher.class);
    doThrow(failure).when(dispatcher).dispatchRead(eq("packages"), any(), eq(HttpMethod.GET));
    var mvc = MockMvcBuilders.standaloneSetup(new RepositoryProtocolController(dispatcher))
        .setControllerAdvice(new RepositoryErrorAdvice(), new ComposerErrorAdvice(),
            new NpmErrorAdvice(), new CargoErrorAdvice(), new PubErrorAdvice())
        .build();
    var response = mvc.perform(get("/repository/packages/file")).andReturn().getResponse();
    assertEquals(status, response.getStatus());
    var body = new ObjectMapper().readTree(response.getContentAsByteArray());
    assertEquals(expected, body.at(pointer).asText());
  }

  private static Stream<Arguments> httpErrors() {
    return Stream.of(
        Arguments.of(new RepositoryExceptions.LayoutPolicyViolation("path"), 400, "/message", "path"),
        Arguments.of(new RepositoryExceptions.VersionPolicyViolation("version"), 400, "/message", "version"),
        Arguments.of(new RepositoryExceptions.WritePolicyDenied("write"), 400, "/message", "write"),
        Arguments.of(new RepositoryExceptions.BadRequestException("body"), 400, "/message", "body"),
        Arguments.of(new RepositoryExceptions.MethodNotAllowed("verb"), 405, "/message", "verb"),
        Arguments.of(new RepositoryExceptions.BadUpstreamException(null), 502, "/message", "Bad Gateway"),
        Arguments.of(new NpmExceptions.NpmNotFoundException("missing"), 404, "/error", "missing"),
        Arguments.of(new NpmExceptions.BadRequestException("body"), 400, "/error", "body"),
        Arguments.of(new NpmExceptions.WritePolicyDenied("write"), 400, "/error", "write"),
        Arguments.of(new NpmExceptions.MethodNotAllowed("verb"), 405, "/error", "verb"),
        Arguments.of(new NpmExceptions.BadUpstreamException("remote"), 502, "/error", "remote"),
        Arguments.of(new CargoExceptions.WritePolicyDenied("write"), 400, "/errors/0/detail", "write"),
        Arguments.of(new CargoExceptions.MethodNotAllowed("verb"), 405, "/errors/0/detail", "verb"),
        Arguments.of(new CargoExceptions.BadUpstreamException("remote"), 502, "/errors/0/detail", "remote"),
        Arguments.of(new RepositoryExceptions.InvalidMultipartFields(new IOException("unreadable")),
            400, "/error/message", "Invalid Pub multipart fields"),
        Arguments.of(new PubExceptions.PubNotFoundException("missing"), 404, "/error/code", "not_found"),
        Arguments.of(new PubExceptions.WritePolicyDenied("write"), 400, "/error/code", "bad_request"),
        Arguments.of(new PubExceptions.MethodNotAllowed("verb"), 405, "/error/code", "method_not_allowed"),
        Arguments.of(new PubExceptions.BadUpstreamException("remote"), 502, "/error/code", "bad_upstream"));
  }

  @Test
  void npmMinimumReleaseAgeDenialIsNotFoundAndNotCacheable() {
    NpmErrorAdvice advice = new NpmErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.npmReleaseAgeDenied(
        new NpmExceptions.ReleaseAgeDenied("release is too new"));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    assertEquals("no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertEquals(false, response.getBody().get("success"));
    assertEquals("release is too new", response.getBody().get("error"));
  }

  @Test
  void releaseAgeDenialIsForbiddenAndNotCacheable() {
    RepositoryErrorAdvice advice = new RepositoryErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.releaseAgeDenied(
        new ReleaseAgeDeniedException("Artifact is currently quarantined.", Instant.EPOCH));

    assertEquals(HttpStatus.FORBIDDEN, response.getStatusCode());
    assertEquals("no-store", response.getHeaders().getFirst(HttpHeaders.CACHE_CONTROL));
    assertEquals(false, response.getBody().get("success"));
    assertEquals("Artifact is currently quarantined.", response.getBody().get("error"));
  }

  @Test
  void notFoundBodyIncludesHttpStatus() {
    RepositoryErrorAdvice advice = new RepositoryErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.notFound(
        new RepositoryExceptions.NotFoundException("io/sentry/sentry-logback/6.9.1/sentry-logback-6.9.1.module"));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    assertEquals(404, response.getBody().get("status"));
    assertEquals("Not Found", response.getBody().get("error"));
    assertEquals("io/sentry/sentry-logback/6.9.1/sentry-logback-6.9.1.module",
        response.getBody().get("message"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void cargoNotFoundUsesCargoErrorBodyShape() {
    CargoErrorAdvice advice = new CargoErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.cargoNotFound(
        new CargoExceptions.CargoNotFoundException("missing-crate"));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    var errors = (java.util.List<Map<String, Object>>) response.getBody().get("errors");
    assertEquals("missing-crate", errors.get(0).get("detail"));
  }

  @Test
  void cargoIndexNotFoundReturnsEmptyNotFoundForSparseIndexMisses() {
    CargoErrorAdvice advice = new CargoErrorAdvice();

    ResponseEntity<Void> response = advice.cargoIndexNotFound(
        new CargoExceptions.CargoIndexNotFoundException("missing-crate"));

    assertEquals(HttpStatus.NOT_FOUND, response.getStatusCode());
    assertEquals(null, response.getBody());
  }

  @Test
  @SuppressWarnings("unchecked")
  void cargoBadRequestUsesCargoErrorBodyShape() {
    CargoErrorAdvice advice = new CargoErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.cargoBadRequest(
        new CargoExceptions.BadRequestException("Invalid Cargo publish body"));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    var errors = (java.util.List<Map<String, Object>>) response.getBody().get("errors");
    assertEquals("Invalid Cargo publish body", errors.get(0).get("detail"));
  }

  @Test
  @SuppressWarnings("unchecked")
  void pubBadRequestUsesPubErrorBodyShapeAndContentType() {
    PubErrorAdvice advice = new PubErrorAdvice();

    ResponseEntity<Map<String, Object>> response = advice.pubBadRequest(
        new PubExceptions.BadRequestException("Invalid Pub upload form token"));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    assertEquals(PubContentTypes.JSON, response.getHeaders().getContentType().toString());
    Map<String, Object> error = (Map<String, Object>) response.getBody().get("error");
    assertEquals("bad_request", error.get("code"));
    assertEquals("Invalid Pub upload form token", error.get("message"));
  }
}
