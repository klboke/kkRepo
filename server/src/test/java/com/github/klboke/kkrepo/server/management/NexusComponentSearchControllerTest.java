package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.ComponentPage;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.SearchCriteria;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class NexusComponentSearchControllerTest {

  @Test
  void searchDelegatesEverySupportedParameter() {
    NexusComponentSearchService service = mock(NexusComponentSearchService.class);
    NexusComponentSearchController controller = new NexusComponentSearchController(service);
    MockHttpServletRequest request = new MockHttpServletRequest();
    ComponentPage expected = new ComponentPage(List.of(), null);
    SearchCriteria criteria = new SearchCriteria("maven-releases", "maven2", "com.acme", "tool", "1.0");
    when(service.search(criteria, "next", request)).thenReturn(expected);

    ComponentPage actual = controller.search(Map.of(
        "repository", "maven-releases",
        "format", "maven2",
        "group", "com.acme",
        "name", "tool",
        "version", "1.0",
        "continuationToken", "next"), request);

    assertSame(expected, actual);
    verify(service).search(criteria, "next", request);
  }

  @Test
  void unsupportedParametersIncludingKeywordSearchAreRejected() {
    NexusComponentSearchService service = mock(NexusComponentSearchService.class);
    NexusComponentSearchController controller = new NexusComponentSearchController(service);
    MockHttpServletRequest request = new MockHttpServletRequest();

    for (Map<String, String> parameters : List.of(
        Map.of("q", "tool"),
        Map.of("format", "maven2", "sort", "version"),
        Map.of("format", "maven2", "maven.extension", "jar"))) {
      InvalidSearchRequestException failure = assertThrows(
          InvalidSearchRequestException.class, () -> controller.search(parameters, request));
      String parameter = parameters.keySet().stream().filter(key -> !key.equals("format"))
          .findFirst().orElseThrow();
      assertEquals("Unsupported component search parameter: " + parameter, failure.getMessage());
    }
    verifyNoInteractions(service);
    assertEquals(HttpStatus.BAD_REQUEST, controller.invalidSearch(null).getStatusCode());
  }
}
