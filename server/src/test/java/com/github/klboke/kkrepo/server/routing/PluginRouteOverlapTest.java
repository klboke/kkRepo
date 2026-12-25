package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.plugin.api.FormatId;
import com.github.klboke.kkrepo.plugin.api.RepositoryKind;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.plugin.api.RepositoryRequest;
import com.github.klboke.kkrepo.plugin.api.RepositoryResponse;
import com.github.klboke.kkrepo.plugin.gitlfs.GitLfsProtocolPlugin;
import com.github.klboke.kkrepo.protocol.gitlfs.GitLfsHostOperations;
import com.github.klboke.kkrepo.server.routing.ohpm.OhpmProtocolHandler;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

/** A plugin route may not take requests from a built-in handler or from another plugin. */
class PluginRouteOverlapTest {

  @Test
  void anExternalPluginCannotTakeRequestsFromTheClasspathGitLfsPlugin() {
    RepositoryProtocolHandler external =
        plugin("gitlfs", RepositoryKind.HOSTED, "POST", "info/lfs/objects/batch");
    GitLfsHostOperations host = mock(GitLfsHostOperations.class);

    for (List<RepositoryProtocolHandler> handlers : List.of(
        List.of(new GitLfsProtocolPlugin(), external),
        List.of(external, new GitLfsProtocolPlugin()))) {
      IllegalStateException error = assertThrows(IllegalStateException.class,
          () -> new PluginProtocolDispatcher(handlers, List.of(host)));

      assertTrue(error.getMessage().contains("info/lfs/objects/batch"), error.getMessage());
      assertTrue(error.getMessage().contains(GitLfsProtocolPlugin.class.getName()), error.getMessage());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"api/publish", "api/**"})
  void aPluginCannotTakeRequestsFromTheBuiltInOhpmHandler(String pattern) {
    OhpmProtocolHandler ohpm = new OhpmProtocolHandler(null, null, null, null, null, null);
    PluginProtocolDispatcher plugins = new PluginProtocolDispatcher(
        List.of(plugin("ohpm", RepositoryKind.HOSTED, "POST", pattern)));

    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> new RepositoryProtocolDispatcher(
            mock(RepositoryRuntimeRegistry.class), List.of(ohpm, plugins)));

    assertTrue(error.getMessage().contains(pattern), error.getMessage());
    assertTrue(error.getMessage().contains(OhpmProtocolHandler.class.getName()), error.getMessage());
  }

  @ParameterizedTest
  @CsvSource({
      "a/b, **, true", "a/**, **, true", "**, a/b, true",
      "a/b, a/**, true", "a, a/**, true", "a/**, a/b/c, true",
      "a/**, a/b/**, true", "a/b/**, a/**, true",
      "a/b, a/c, false", "ab, a/**, false", "a/**, ab, false", "ab/**, a/**, false"})
  void overlapCoversExactPrefixAndWildcardPatterns(String pattern, String other, boolean overlaps) {
    RepositoryProtocolHandler first = plugin("helm", RepositoryKind.HOSTED, "POST", pattern);
    RepositoryProtocolHandler second = plugin("helm", RepositoryKind.HOSTED, "POST", other);
    List<LegacyRepositoryProtocolHandler> withBuiltIn =
        List.of(builtIn(other, false), new PluginProtocolDispatcher(List.of(first)));
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);

    if (overlaps) {
      assertThrows(IllegalStateException.class,
          () -> new PluginProtocolDispatcher(List.of(first, second)));
      assertThrows(IllegalStateException.class,
          () -> new RepositoryProtocolDispatcher(runtimes, withBuiltIn));
    } else {
      assertEquals(2, new PluginProtocolDispatcher(List.of(first, second)).routes().size());
      new RepositoryProtocolDispatcher(runtimes, withBuiltIn);
    }
  }

  @Test
  void overlapIsLimitedToTheSameFormatKindMethodAndToOtherHandlers() {
    RepositoryProtocolHandler nested = new Plugin(List.of(
        route("raw", RepositoryKind.HOSTED, "GET", "**"),
        route("raw", RepositoryKind.HOSTED, "GET", "api/details")));

    PluginProtocolDispatcher dispatcher = new PluginProtocolDispatcher(List.of(nested,
        plugin("raw", RepositoryKind.HOSTED, "POST", "**"),
        plugin("raw", RepositoryKind.PROXY, "GET", "**"),
        plugin("helm", RepositoryKind.HOSTED, "GET", "**")));

    assertEquals(5, dispatcher.routes().size());
  }

  @Test
  void aPluginRouteMayOverlapTheExplicitCompatibilityFallback() throws Exception {
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    when(runtimes.resolve("repo")).thenReturn(Optional.of(new RepositoryRuntime(
        1L, "repo", RepositoryFormat.HELM, RepositoryType.HOSTED, "helm-hosted", true, 1L,
        null, null, null, true, null, null, null, null, null, List.of())));
    RepositoryProtocolDispatcher dispatcher = new RepositoryProtocolDispatcher(runtimes,
        List.of(builtIn("**", true), new PluginProtocolDispatcher(
            List.of(plugin("helm", RepositoryKind.HOSTED, "POST", "api/charts")))));

    assertEquals(204, status(dispatcher, "api/charts"));
    assertEquals(200, status(dispatcher, "other"));
  }

  private static int status(RepositoryProtocolDispatcher dispatcher, String path) throws Exception {
    return dispatcher.dispatch("repo", new MockHttpServletRequest("POST", "/repository/repo/" + path),
        HttpMethod.POST, null).getStatusCode().value();
  }

  private static com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute route(
      String format, RepositoryKind kind, String method, String pattern) {
    return new com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute(
        new FormatId(format), kind, method, pattern, 0);
  }

  private static RepositoryProtocolHandler plugin(
      String format, RepositoryKind kind, String method, String pattern) {
    return new Plugin(List.of(route(format, kind, method, pattern)));
  }

  private static LegacyRepositoryProtocolHandler builtIn(String pattern, boolean fallback) {
    return new LegacyRepositoryProtocolHandler() {
      @Override
      public Collection<RepositoryProtocolRoute> routes() {
        return List.of(new RepositoryProtocolRoute(
            RepositoryFormat.HELM, RepositoryType.HOSTED, HttpMethod.POST, pattern, 0));
      }

      @Override
      public boolean compatibilityFallback() {
        return fallback;
      }

      @Override
      public ResponseEntity<?> handle(RepositoryProtocolRequest request) {
        return ResponseEntity.ok().build();
      }
    };
  }

  private record Plugin(
      Collection<com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute> routes)
      implements RepositoryProtocolHandler {
    @Override
    public RepositoryResponse handle(RepositoryRequest request) {
      return RepositoryResponse.noContent();
    }
  }
}
