package com.github.klboke.kkrepo.server.upload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyExceptions;
import com.github.klboke.kkrepo.server.cargo.CargoExceptions;
import com.github.klboke.kkrepo.server.npm.NpmExceptions;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.swift.SwiftExceptions;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class ComponentUploadErrorAdviceTest {

  private final ComponentUploadErrorAdvice advice = new ComponentUploadErrorAdvice();

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(ints = {400, 403, 405, 413, 598})
  void ohpmUploadPreservesProtocolStatusIncludingTransientFailure(int status) throws Exception {
    ComponentUploadService service = mock(ComponentUploadService.class);
    doThrow(new com.github.klboke.kkrepo.protocol.ohpm.OhpmException(status, "OHPM test rejection"))
        .when(service).upload(anyString(), anyMap(), any(), any(), anyString());
    MockMvc mvc = MockMvcBuilders.standaloneSetup(new ComponentUploadController(service))
        .setControllerAdvice(advice).build();
    mvc.perform(multipart("/service/rest/v1/components").param("repository", "ohpm"))
        .andExpect(result -> assertEquals(status, result.getResponse().getStatus()));
  }

  @Test
  void cargoUploadBadRequestUsesUploadErrorBody() {
    ResponseEntity<Map<String, String>> response =
        advice.invalidContent(new CargoExceptions.BadRequestException("Invalid .crate upload"));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    assertEquals("Invalid .crate upload", response.getBody().get("error"));
  }

  @Test
  void cargoUploadWritePolicyDeniedUsesBadRequest() {
    ResponseEntity<Map<String, String>> response =
        advice.invalidContent(new CargoExceptions.WritePolicyDenied("Cargo asset already exists"));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    assertEquals("Cargo asset already exists", response.getBody().get("error"));
  }

  @Test
  void cargoUploadMethodNotAllowedUsesMethodNotAllowed() {
    ResponseEntity<Map<String, String>> response =
        advice.methodNotAllowed(new CargoExceptions.MethodNotAllowed("Operation is only valid on hosted Cargo repositories"));

    assertEquals(HttpStatus.METHOD_NOT_ALLOWED, response.getStatusCode());
    assertEquals("Operation is only valid on hosted Cargo repositories", response.getBody().get("error"));
  }

  @Test
  void terraformUploadBadRequestUsesUploadErrorBody() {
    ResponseEntity<Map<String, String>> response =
        advice.invalidContent(new RepositoryExceptions.BadRequestException("Invalid Terraform archive"));

    assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
    assertEquals("Invalid Terraform archive", response.getBody().get("error"));
  }

  @Test
  void swiftComponentUploadPreservesProtocolFailureStatus() throws Exception {
    ComponentUploadService uploadService = mock(ComponentUploadService.class);
    doThrow(new SwiftExceptions.UnprocessableEntity("Invalid Swift source archive"))
        .when(uploadService)
        .upload(anyString(), anyMap(), any(), any(), anyString());
    MockMvc mvc = MockMvcBuilders
        .standaloneSetup(new ComponentUploadController(uploadService))
        .setControllerAdvice(advice)
        .build();

    String responseBody = mvc.perform(multipart("/service/rest/v1/components")
            .param("repository", "swift-hosted"))
        .andExpect(status().isUnprocessableEntity())
        .andReturn()
        .getResponse()
        .getContentAsString();

    assertEquals("{\"error\":\"Invalid Swift source archive\"}", responseBody);
  }

  @ParameterizedTest
  @MethodSource("ansibleUploadFailures")
  void ansibleComponentUploadPreservesProtocolFailureStatus(
      AnsibleGalaxyExceptions.GalaxyException failure, HttpStatus expectedStatus)
      throws Exception {
    ComponentUploadService uploadService = mock(ComponentUploadService.class);
    doThrow(failure)
        .when(uploadService)
        .upload(anyString(), anyMap(), any(), any(), anyString());
    MockMvc mvc = MockMvcBuilders
        .standaloneSetup(new ComponentUploadController(uploadService))
        .setControllerAdvice(advice)
        .build();

    String responseBody = mvc.perform(multipart("/service/rest/v1/components")
            .param("repository", "ansible-hosted"))
        .andExpect(result -> assertEquals(
            expectedStatus.value(), result.getResponse().getStatus()))
        .andReturn()
        .getResponse()
        .getContentAsString();

    assertEquals("{\"error\":\"" + failure.getMessage() + "\"}", responseBody);
  }

  @ParameterizedTest
  @MethodSource("uploadFailures")
  void mapsEachProtocolFailureThroughSpring(RuntimeException failure, int status) throws Exception {
    ComponentUploadService service = mock(ComponentUploadService.class);
    doThrow(failure).when(service).upload(anyString(), anyMap(), any(), any(), anyString());
    var mvc = MockMvcBuilders.standaloneSetup(new ComponentUploadController(service))
        .setControllerAdvice(advice).build();
    var response = mvc.perform(multipart("/service/rest/v1/components").param("repository", "hosted"))
        .andReturn().getResponse();
    assertEquals(status, response.getStatus());
    String message = failure.getMessage() == null ? HttpStatus.valueOf(status).getReasonPhrase() : failure.getMessage();
    assertEquals("{\"error\":\"" + message + "\"}", response.getContentAsString());
  }

  private static Stream<Arguments> uploadFailures() {
    return Stream.of(
        Arguments.of(new RepositoryExceptions.LayoutPolicyViolation("layout"), 400),
        Arguments.of(new RepositoryExceptions.VersionPolicyViolation("version"), 400),
        Arguments.of(new RepositoryExceptions.BadRequestException("invalid archive"), 400),
        Arguments.of(new RepositoryExceptions.WritePolicyDenied("exists"), 400),
        Arguments.of(new RepositoryExceptions.NotFoundException(null), 404),
        Arguments.of(new RepositoryExceptions.MethodNotAllowed("method"), 405),
        Arguments.of(new NpmExceptions.BadRequestException("npm"), 400),
        Arguments.of(new NpmExceptions.WritePolicyDenied("npm"), 400),
        Arguments.of(new NpmExceptions.NpmNotFoundException("npm"), 404),
        Arguments.of(new NpmExceptions.MethodNotAllowed("npm"), 405),
        Arguments.of(new PypiExceptions.BadRequestException("PyPI"), 400),
        Arguments.of(new PypiExceptions.WritePolicyDenied("PyPI"), 400),
        Arguments.of(new PypiExceptions.PypiNotFoundException("PyPI"), 404),
        Arguments.of(new PypiExceptions.MethodNotAllowed("PyPI"), 405),
        Arguments.of(new CargoExceptions.BadRequestException("Cargo"), 400),
        Arguments.of(new CargoExceptions.WritePolicyDenied("Cargo"), 400),
        Arguments.of(new CargoExceptions.CargoNotFoundException("Cargo"), 404),
        Arguments.of(new CargoExceptions.MethodNotAllowed("Cargo"), 405),
        Arguments.of(new PubExceptions.BadRequestException("Pub"), 400),
        Arguments.of(new PubExceptions.WritePolicyDenied("Pub"), 400),
        Arguments.of(new PubExceptions.PubNotFoundException("Pub"), 404),
        Arguments.of(new PubExceptions.MethodNotAllowed("Pub"), 405));
  }

  private static Stream<Arguments> ansibleUploadFailures() {
    return Stream.of(
        Arguments.of(
            new AnsibleGalaxyExceptions.BadRequest("Invalid collection archive"),
            HttpStatus.BAD_REQUEST),
        Arguments.of(
            new AnsibleGalaxyExceptions.Conflict("Collection version already exists"),
            HttpStatus.BAD_REQUEST),
        Arguments.of(
            new AnsibleGalaxyExceptions.Forbidden("Repository write policy denied the upload"),
            HttpStatus.FORBIDDEN),
        Arguments.of(
            new AnsibleGalaxyExceptions.ContentTooLarge("Collection archive exceeds the limit"),
            HttpStatus.PAYLOAD_TOO_LARGE));
  }
}
