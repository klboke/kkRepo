package com.github.klboke.kkrepo.server.docker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import com.github.klboke.kkrepo.server.security.RepositorySessionAuthentication;
import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class DockerRegistryAuthorizationTest {
  private final RepositoryRuntime runtime = new RepositoryRuntime(
      65L, "docker-hosted", RepositoryFormat.DOCKER, RepositoryType.HOSTED, "docker-hosted",
      true, 1L, "ALLOW", null, null, true, null, null, null, null, null, List.of());
  private final RepositoryRuntimeRegistry registry = mock(RepositoryRuntimeRegistry.class);
  private final DockerHostedService hosted = mock(DockerHostedService.class);
  private final DockerAuthService auth = mock(DockerAuthService.class);
  private final AccessDecisionService access = mock(AccessDecisionService.class);
  private final ForwardedHeaderPolicy headers = new ForwardedHeaderPolicy("");
  private final DockerAuthFilter filter = new DockerAuthFilter(
      registry, auth, mock(RepositorySessionAuthentication.class), access, headers);
  private MockMvc mvc;

  @BeforeEach
  void setUp() {
    when(registry.resolve(runtime.name())).thenReturn(Optional.of(runtime));
    when(auth.challenge(anyString(), anyString(), anyString(), nullable(String.class), any(String[].class)))
        .thenCallRealMethod();
    mvc = MockMvcBuilders.standaloneSetup(new DockerRegistryController(
            registry, hosted, mock(DockerProxyService.class), mock(DockerGroupService.class),
            mock(DockerRangeSupport.class), access, headers))
        .setControllerAdvice(new DockerErrorAdvice())
        .addFilters(filter)
        .build();
  }

  @ParameterizedTest
  @CsvSource({"GET,pull", "HEAD,pull", "PUT,'pull,push'", "DELETE,delete"})
  void privateManifestRequiresTheSameScopeForEquivalentRoutes(String method, String scope) throws Exception {
    for (String repository : List.of("docker-hosted", "docker%2dhosted")) {
      var response = mvc.perform(request(HttpMethod.valueOf(method), manifest(repository)))
          .andReturn().getResponse();

      assertEquals(401, response.getStatus(), repository);
      assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
      assertTrue(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)
          .contains("scope=\"repository:docker-hosted/library/alpine:" + scope + "\""));
      if (!method.equals("HEAD")) {
        assertError(response, "UNAUTHORIZED");
      }
    }
    verifyNoInteractions(hosted);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void bearerAndPermissionsUseTheRepositoryThatServesTheManifest(boolean allowed) throws Exception {
    var principal = new PermissionSubject("Local", "reader", Set.of("readers"), "docker-token");
    var subject = new AuthenticatedSubject("Local", "reader", "local", null, principal);
    when(auth.authenticateBearer(any(), eq("token"), eq(runtime.id()), eq(runtime.name()),
        eq("library/alpine"), eq("pull"), any()))
        .thenReturn(Optional.of(new DockerAuthService.BearerAuthentication(subject, false)));
    var permission = new RepositoryPermission(
        runtime.name(), RepositoryFormat.DOCKER, "/v2/library/alpine/manifests/latest", PermissionAction.READ);
    when(access.decide(principal, permission))
        .thenReturn(allowed ? AccessDecision.allow() : AccessDecision.deny("no read"));
    when(hosted.getManifest(runtime, "library/alpine", "latest", false)).thenReturn(DockerResponse.noBody(200));

    var response = mvc.perform(get(manifest("docker%2Dhosted")).header(HttpHeaders.AUTHORIZATION, "Bearer token"))
        .andReturn().getResponse();

    assertEquals(allowed ? 200 : 401, response.getStatus());
    verify(registry).resolve(runtime.name());
    verify(access).decide(principal, permission);
    if (allowed) {
      verify(hosted).getManifest(runtime, "library/alpine", "latest", false);
    } else {
      verifyNoInteractions(hosted);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"repo%2Fchild", "repo%5Cchild", "repo%", "repo%FF", "%2e%2e"})
  void invalidRepositoryIsRejectedBeforeLookupOrDispatch(String repository) throws Exception {
    var request = new MockHttpServletRequest("GET", "/v2/" + repository + "/library/alpine/manifests/latest");
    var response = new MockHttpServletResponse();
    var chain = new MockFilterChain();

    filter.doFilter(request, response, chain);

    assertEquals(400, response.getStatus());
    assertEquals(DockerConstants.API_VERSION, response.getHeader(DockerConstants.API_VERSION_HEADER));
    assertError(response, "NAME_INVALID");
    assertNull(chain.getRequest());
    verifyNoInteractions(registry, hosted);
  }

  @Test
  void connectorMappingOwnsTheRepositoryAndKeepsTheFullImageName() throws Exception {
    var response = mvc.perform(get(URI.create("/v2/team%2dtools/alpine/manifests/latest"))
            .requestAttr(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE, runtime.name()))
        .andReturn().getResponse();

    assertEquals(401, response.getStatus());
    assertTrue(response.getHeader(HttpHeaders.WWW_AUTHENTICATE)
        .contains("scope=\"repository:team-tools/alpine:pull\""));
    verify(registry).resolve(runtime.name());
    verifyNoInteractions(hosted);
  }

  @Test
  void repositoryIsDecodedOnlyOnce() throws Exception {
    var response = mvc.perform(get(manifest("docker%252dhosted"))).andReturn().getResponse();

    assertEquals(404, response.getStatus());
    assertError(response, "NAME_UNKNOWN");
    verify(registry).resolve("docker%2dhosted");
    verify(registry, never()).resolve(runtime.name());
    verifyNoInteractions(hosted);
  }

  private static URI manifest(String repository) {
    // The String overload of MockMvc request builders would escape the percent signs again.
    return URI.create("/v2/" + repository + "/library/alpine/manifests/latest");
  }

  private static void assertError(MockHttpServletResponse response, String code) throws Exception {
    assertEquals("application/json", response.getContentType());
    var body = new ObjectMapper().readTree(response.getContentAsByteArray());
    assertEquals(code, body.at("/errors/0/code").asText());
  }
}
