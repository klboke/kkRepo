package com.github.klboke.kkrepo.server.routing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.github.klboke.kkrepo.plugin.api.FormatId;
import com.github.klboke.kkrepo.plugin.api.RepositoryKind;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.plugin.api.RepositoryRequest;
import com.github.klboke.kkrepo.plugin.api.RepositoryResponse;
import com.github.klboke.kkrepo.server.RepositoryProtocolController;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.web.bind.annotation.RequestMapping;

/** A plugin route whose method never reaches the repository controller fails startup. */
class PluginRouteMethodTest {

  @ParameterizedTest
  @ValueSource(strings = {"PATCH", "OPTIONS", "TRACE", "PROPFIND"})
  void rejectsMethodsTheRepositoryControllerDoesNotMap(String method) {
    IllegalStateException error = assertThrows(IllegalStateException.class,
        () -> new PluginProtocolDispatcher(List.of(new Plugin(method))));

    assertTrue(error.getMessage().contains(method + " api/item"), error.getMessage());
    assertTrue(error.getMessage().contains(Plugin.class.getName()), error.getMessage());
    assertTrue(error.getMessage().contains("GET, HEAD, PUT, DELETE, POST"), error.getMessage());
  }

  @Test
  void acceptsExactlyTheMethodsTheRepositoryControllerMaps() {
    Set<String> mapped = Arrays.stream(RepositoryProtocolController.class.getDeclaredMethods())
        .map(method -> AnnotatedElementUtils.findMergedAnnotation(method, RequestMapping.class))
        .filter(Objects::nonNull)
        .flatMap(mapping -> Arrays.stream(mapping.method()))
        .map(Enum::name)
        .collect(Collectors.toSet());

    assertEquals(Set.of("GET", "HEAD", "POST", "PUT", "DELETE"), mapped);
    for (String method : mapped) {
      assertEquals(1, new PluginProtocolDispatcher(List.of(new Plugin(method))).routes().size());
    }
  }

  private record Plugin(String method) implements RepositoryProtocolHandler {
    @Override
    public Collection<RepositoryProtocolRoute> routes() {
      return List.of(RepositoryProtocolRoute.exactPath(
          new FormatId("raw"), RepositoryKind.HOSTED, method, "api/item", 0));
    }

    @Override
    public RepositoryResponse handle(RepositoryRequest request) {
      return RepositoryResponse.noContent();
    }
  }
}
