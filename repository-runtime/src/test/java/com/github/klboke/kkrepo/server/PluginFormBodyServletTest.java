package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.plugin.api.FormatId;
import com.github.klboke.kkrepo.plugin.api.RepositoryKind;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.plugin.api.RepositoryRequest;
import com.github.klboke.kkrepo.plugin.api.RepositoryResponse;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.PluginProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.runtime.RepositoryDispatchPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.context.PropertyPlaceholderAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.tomcat.autoconfigure.servlet.TomcatServletWebServerAutoConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.boot.webmvc.autoconfigure.DispatcherServletAutoConfiguration;
import org.springframework.boot.webmvc.autoconfigure.WebMvcAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.web.HttpRequestHandler;
import org.springframework.web.filter.FormContentFilter;

/**
 * Form-encoded bodies over HTTP: Tomcat, the filters Spring Boot auto-configures (including its
 * {@link FormContentFilter}), the repository controller and both dispatchers.
 */
class PluginFormBodyServletTest {
  private static final String FORM = "field=value&tag=from-form&space=a+b%20c";

  @ParameterizedTest
  @CsvSource({
      "buffered, POST, /repository", "buffered, PUT, /repository", "buffered, DELETE, /repository",
      "streamed, POST, /repository", "streamed, PUT, /repository", "streamed, DELETE, /repository",
      "buffered, PUT, /content/artifacts"})
  void aPluginReceivesTheOriginalFormBytesAndOnlyTheQueryParameters(
      String repository, String method, String prefix) throws Exception {
    try (var server = start(prefix)) {
      assertEquals("query={q=1, tag=from-query} body=" + FORM,
          send(server, method, prefix + "/" + repository + "/item?tag=from-query&q=1"));
    }
  }

  @Test
  void aBuiltInHandlerReceivesTheOriginalFormBytes() throws Exception {
    try (var server = start("/repository")) {
      assertEquals("builtin body=" + FORM,
          send(server, "PUT", "/repository/builtin/item?tag=from-query"));
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"/service/rest/form", "/repository-admin/form"})
  void otherEndpointsStillReadFormFieldsFromAPut(String path) throws Exception {
    try (var server = start("/repository")) {
      assertEquals("field=value", send(server, "PUT", path));
    }
  }

  private static ServerHandle start(String prefix) {
    return new ServerHandle((WebServerApplicationContext) new SpringApplicationBuilder(Server.class)
        .web(WebApplicationType.SERVLET)
        .properties(Map.of("server.port", "0", "spring.main.banner-mode", "off",
            "kkrepo.compatibility.repository-url-prefix", prefix))
        .run());
  }

  private static String send(ServerHandle server, String method, String target)
      throws IOException, InterruptedException {
    HttpRequest request = HttpRequest.newBuilder(
            URI.create("http://localhost:" + server.context().getWebServer().getPort() + target))
        .header("Content-Type", "application/x-www-form-urlencoded")
        .method(method, HttpRequest.BodyPublishers.ofString(FORM)).build();
    HttpResponse<String> response =
        HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    assertEquals(200, response.statusCode(), response.body());
    return response.body();
  }

  private record ServerHandle(WebServerApplicationContext context) implements AutoCloseable {
    @Override
    public void close() {
      ((org.springframework.context.ConfigurableApplicationContext) context).close();
    }
  }

  /**
   * Scans the runtime for a filter replacing the auto-configured one, as the application does.
   * Deliberately no stereotype annotation: the application's own component scan must not find it.
   */
  @ImportAutoConfiguration({PropertyPlaceholderAutoConfiguration.class,
      TomcatServletWebServerAutoConfiguration.class,
      DispatcherServletAutoConfiguration.class, WebMvcAutoConfiguration.class})
  @ComponentScan(basePackageClasses = RepositoryProtocolController.class, useDefaultFilters = false,
      includeFilters = @ComponentScan.Filter(
          type = FilterType.ASSIGNABLE_TYPE, classes = FormContentFilter.class))
  @Import({RepositoryUrlPrefix.class, RepositoryProtocolController.class})
  static class Server {
    @Bean
    RepositoryProtocolDispatcher dispatcher() {
      RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
      var buffered = runtime("buffered", RepositoryFormat.RAW);
      var streamed = runtime("streamed", RepositoryFormat.HELM);
      var builtin = runtime("builtin", RepositoryFormat.NPM);
      when(runtimes.resolve("buffered")).thenReturn(buffered);
      when(runtimes.resolve("streamed")).thenReturn(streamed);
      when(runtimes.resolve("builtin")).thenReturn(builtin);
      return new RepositoryProtocolDispatcher(runtimes,
          List.of(new BuiltIn(), new PluginProtocolDispatcher(
              List.of(new Echo("raw", false), new Echo("helm", true)))));
    }

    @Bean
    RepositoryDispatchPolicy policy() {
      return (runtime, path, request) -> runtime;
    }

    @Bean({"/service/rest/form", "/repository-admin/form"})
    HttpRequestHandler form() {
      return (request, response) ->
          response.getWriter().write("field=" + request.getParameter("field"));
    }

    private static Optional<RepositoryRuntime> runtime(String name, RepositoryFormat format) {
      return Optional.of(new RepositoryRuntime(1L, name, format, RepositoryType.HOSTED,
          format.id() + "-hosted", true, 1L, null, null, null, true, null, null, null, null, null,
          List.of()));
    }
  }

  private record Echo(String format, boolean streamsRequestBody) implements RepositoryProtocolHandler {
    @Override
    public Collection<RepositoryProtocolRoute> routes() {
      return Stream.of("POST", "PUT", "DELETE").map(method -> RepositoryProtocolRoute.anyPath(
          new FormatId(format), RepositoryKind.HOSTED, method, 0)).toList();
    }

    @Override
    public RepositoryResponse handle(RepositoryRequest request) throws IOException {
      return RepositoryResponse.ok(("query=" + new TreeMap<>(request.queryParameters()) + " body="
          + new String(request.openBody().readAllBytes(), StandardCharsets.UTF_8))
          .getBytes(StandardCharsets.UTF_8));
    }
  }

  private static final class BuiltIn implements LegacyRepositoryProtocolHandler {
    @Override
    public Collection<com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute> routes() {
      return List.of(com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute.anyPath(
          RepositoryFormat.NPM, RepositoryType.HOSTED, HttpMethod.PUT, 0));
    }

    @Override
    public ResponseEntity<?> handle(RepositoryProtocolRequest request) throws IOException {
      return ResponseEntity.ok(("builtin body=" + new String(
          request.servletRequest().getInputStream().readAllBytes(), StandardCharsets.UTF_8))
          .getBytes(StandardCharsets.UTF_8));
    }
  }
}
