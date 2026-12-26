package com.github.klboke.kkrepo.server;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.plugin.api.FormatId;
import com.github.klboke.kkrepo.plugin.api.RepositoryKind;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.plugin.api.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.plugin.api.RepositoryRequest;
import com.github.klboke.kkrepo.plugin.api.RepositoryResponse;
import com.github.klboke.kkrepo.server.routing.PluginProtocolDispatcher;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolDispatcher;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

/** Plugin responses to write requests, through the real controller and Spring MVC. */
class PluginWriteResponseMvcTest {
  /** Not valid UTF-8, so a text or JSON conversion would alter it. */
  private static final byte[] BINARY = {0, (byte) 0xff, 1, (byte) 0xc3, 2};

  @ParameterizedTest
  @ValueSource(strings = {"POST", "PUT", "DELETE"})
  void aStreamedResponseIsWrittenAsynchronously(String method) throws Exception {
    MockMvc mvc = mvc(RepositoryResponse.streaming(202,
        Map.of("Content-Type", List.of("application/octet-stream"), "X-Plugin", List.of("yes")),
        output -> output.write(BINARY)));

    var started = mvc.perform(request(HttpMethod.valueOf(method), "/repository/repo/item")).andReturn();
    assertTrue(started.getRequest().isAsyncStarted());
    var response = mvc.perform(asyncDispatch(started)).andReturn().getResponse();

    assertEquals(202, response.getStatus());
    assertEquals("application/octet-stream", response.getContentType());
    assertEquals("yes", response.getHeader("X-Plugin"));
    assertArrayEquals(BINARY, response.getContentAsByteArray());
  }

  @ParameterizedTest
  @ValueSource(strings = {"POST", "PUT", "DELETE"})
  void bufferedAndEmptyResponsesCompleteOnTheRequestThread(String method) throws Exception {
    for (byte[] body : List.of(BINARY, new byte[0])) {
      var result = mvc(new RepositoryResponse(200,
          Map.of("Content-Type", List.of("application/octet-stream")), body))
          .perform(request(HttpMethod.valueOf(method), "/repository/repo/item")).andReturn();

      assertFalse(result.getRequest().isAsyncStarted());
      assertEquals(200, result.getResponse().getStatus());
      assertArrayEquals(body, result.getResponse().getContentAsByteArray());
    }
  }

  private static MockMvc mvc(RepositoryResponse response) {
    RepositoryProtocolHandler handler = new RepositoryProtocolHandler() {
      @Override
      public Collection<RepositoryProtocolRoute> routes() {
        return Stream.of("POST", "PUT", "DELETE").map(method -> RepositoryProtocolRoute.anyPath(
            new FormatId("raw"), RepositoryKind.HOSTED, method, 0)).toList();
      }

      @Override
      public RepositoryResponse handle(RepositoryRequest request) {
        return response;
      }
    };
    RepositoryRuntimeRegistry runtimes = mock(RepositoryRuntimeRegistry.class);
    when(runtimes.resolve("repo")).thenReturn(Optional.of(new RepositoryRuntime(
        1L, "repo", RepositoryFormat.RAW, RepositoryType.HOSTED, "raw-hosted", true, 1L,
        null, null, null, true, null, null, null, null, null, List.of())));
    return MockMvcBuilders.standaloneSetup(new RepositoryProtocolController(
        new RepositoryProtocolDispatcher(
            runtimes, List.of(new PluginProtocolDispatcher(List.of(handler)))))).build();
  }
}
