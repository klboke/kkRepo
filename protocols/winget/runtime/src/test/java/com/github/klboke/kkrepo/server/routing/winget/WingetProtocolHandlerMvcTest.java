package com.github.klboke.kkrepo.server.routing.winget;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.protocol.winget.WingetException;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetManifestParser;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.winget.WingetService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.support.PropertySourcesPlaceholderConfigurer;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockServletContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;

/**
 * The winget protocol answers through the real Spring MVC controller, because the controller
 * declares {@code ResponseEntity<StreamingResponseBody>} for GET: a handler that returns any other
 * body type there fails to serialize during a live request, which direct handler calls do not
 * catch. Covers both URL layouts and the error paths.
 */
class WingetProtocolHandlerMvcTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final String MANIFEST_BODY = """
      {"PackageIdentifier":"Contoso.Tool","Versions":[
        {"PackageIdentifier":"Contoso.Tool","PackageVersion":"1.2.3",
         "DefaultLocale":{"PackageLocale":"en-US","Publisher":"Contoso","PackageName":"Contoso Tool","ShortDescription":"Contoso tool for tests"},
         "Installers":[{"InstallerType":"msi","Architecture":"x64",
           "InstallerUrl":"https://contoso.example/setup.msi","InstallerSha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08"}]}]}
      """;

  private WingetService service;
  private MockMvc mvc;

  @BeforeEach
  void startSpringMvc() {
    AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext();
    context.setServletContext(new MockServletContext());
    context.register(Config.class);
    context.refresh();
    service = context.getBean(WingetService.class);
    mvc = MockMvcBuilders.webAppContextSetup(context).build();
  }

  @ParameterizedTest
  @ValueSource(strings = {"/repository/wh/information", "/repository/wh/api/information"})
  void informationStreamsAsJsonThroughSpringMvc(String url) throws Exception {
    MvcResult started = mvc.perform(get(url)).andExpect(request().asyncStarted()).andReturn();

    mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
        .andExpect(content().contentType("application/json"))
        .andExpect(result -> assertEquals("kkrepo-wh", json(result).path("Data")
            .path("SourceIdentifier").asText()));
  }

  @Test
  void publishedManifestReadStreamsThroughSpringMvc() throws Exception {
    when(service.manifest(any(), eq("Contoso.Tool"), eq("1.2.3"), eq(null)))
        .thenReturn(manifest());
    for (String url : new String[] {"/repository/wh/packageManifests/Contoso.Tool",
        "/repository/wh/api/packageManifests/Contoso.Tool"}) {
      MvcResult started = mvc.perform(get(url).param("Version", "1.2.3"))
          .andExpect(request().asyncStarted()).andReturn();

      mvc.perform(asyncDispatch(started)).andExpect(status().isOk())
          .andExpect(result -> assertEquals("Contoso.Tool", json(result)
              .path("Data").path("PackageIdentifier").asText()));
    }
  }

  @Test
  void errorResponsesStreamThroughSpringMvc() throws Exception {
    when(service.manifest(any(), eq("Fabrikam.Missing"), any(), any()))
        .thenThrow(WingetException.notFound("Package manifest not found: Fabrikam.Missing"));

    MvcResult started = mvc.perform(get("/repository/wh/api/packageManifests/Fabrikam.Missing"))
        .andExpect(request().asyncStarted()).andReturn();

    mvc.perform(asyncDispatch(started)).andExpect(status().isNotFound())
        .andExpect(result -> assertEquals("NotFound", json(result).path("code").asText()));
  }

  private static JsonNode json(MvcResult result) throws Exception {
    return MAPPER.readTree(result.getResponse().getContentAsByteArray());
  }

  private static WingetManifest manifest() {
    try {
      return new WingetManifestParser().parse(MAPPER.readTree(MANIFEST_BODY));
    } catch (Exception invalid) {
      throw new IllegalStateException(invalid);
    }
  }

  @Configuration
  static class Config {
    @Bean
    static PropertySourcesPlaceholderConfigurer placeholders() {
      // Resolves the repository URL prefix placeholder in the controller mapping.
      return new PropertySourcesPlaceholderConfigurer();
    }

    @Bean
    RepositoryProtocolController controller(RepositoryProtocolDispatcher dispatcher) {
      return new RepositoryProtocolController(dispatcher);
    }

    @Bean
    WingetService wingetService() {
      return mock(WingetService.class);
    }

    @Bean
    RepositoryDispatchPolicy routingPolicy() {
      return mock(RepositoryDispatchPolicy.class);
    }

    @Bean
    RepositoryProtocolDispatcher dispatcher(WingetService service) throws Exception {
      WingetProtocolHandler handler = new WingetProtocolHandler(service, MAPPER);
      RepositoryRuntime runtime = new RepositoryRuntime(1L, "wh", RepositoryFormat.WINGET,
          RepositoryType.HOSTED, "winget-hosted", true, 1L, "ALLOW", null, null, true, null,
          60, 30, true, null, java.util.List.of());
      RepositoryProtocolDispatcher dispatcher = mock(RepositoryProtocolDispatcher.class);
      when(dispatcher.dispatchRead(any(), any(), any())).thenAnswer(invocation -> handler.handle(
          request(runtime, invocation.getArgument(1, HttpServletRequest.class),
              invocation.getArgument(2, HttpMethod.class), null)));
      when(dispatcher.dispatch(any(), any(), any(), any())).thenAnswer(invocation -> handler.handle(
          request(runtime, invocation.getArgument(1, HttpServletRequest.class),
              invocation.getArgument(2, HttpMethod.class), null)));
      return dispatcher;
    }

    private static RepositoryProtocolRequest request(
        RepositoryRuntime runtime, HttpServletRequest servlet, HttpMethod method, Object ignored) {
      String uri = servlet.getRequestURI();
      String prefix = "/repository/" + runtime.name() + "/";
      String path = uri.startsWith(prefix) ? uri.substring(prefix.length()) : uri;
      return new RepositoryProtocolRequest(runtime, runtime.name(), path, method, servlet,
          servlet.getContentType(), null);
    }
  }
}
