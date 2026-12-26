package com.github.klboke.kkrepo.server.management;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.AssetPage;
import com.github.klboke.kkrepo.server.management.NexusAssetManagementService.InvalidSearchRequestException;
import com.github.klboke.kkrepo.server.management.NexusComponentSearchService.SearchCriteria;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;

class NexusAssetControllerTest {

  @Test
  void searchDelegatesSupportedParametersAndRejectsUnsupportedParameters() {
    NexusAssetManagementService service = mock(NexusAssetManagementService.class);
    NexusComponentSearchService searchService = mock(NexusComponentSearchService.class);
    NexusAssetController controller = new NexusAssetController(service, searchService);
    MockHttpServletRequest request = new MockHttpServletRequest();
    AssetPage expected = new AssetPage(List.of(), null);
    SearchCriteria criteria = new SearchCriteria("raw-hosted", "raw", "/tool", "tool", "1.0*", "tool*");
    when(searchService.searchAssets(criteria, "next", request)).thenReturn(expected);

    AssetPage actual = controller.search(Map.of(
        "repository", "raw-hosted",
        "format", "raw",
        "group", "/tool",
        "name", "tool",
        "version", "1.0*",
        "q", "tool*",
        "continuationToken", "next"), request);

    assertSame(expected, actual);
    verify(searchService).searchAssets(criteria, "next", request);

    InvalidSearchRequestException failure = assertThrows(
        InvalidSearchRequestException.class,
        () -> controller.search(Map.of(
            "repository", "raw-hosted",
            "q", "tool",
            "sort", "name"), request));
    assertEquals("Unsupported asset search parameter: sort", failure.getMessage());
    verifyNoInteractions(service);
  }

  @Test
  void getDeleteAndExceptionHandlersPreserveHttpContracts() {
    NexusAssetManagementService service = mock(NexusAssetManagementService.class);
    NexusAssetController controller =
        new NexusAssetController(service, mock(NexusComponentSearchService.class));
    MockHttpServletRequest request = new MockHttpServletRequest();
    when(service.delete("asset-id", request)).thenReturn(HttpStatus.NO_CONTENT.value());
    AssetPage page = new AssetPage(List.of(), null);
    when(service.list("raw-hosted", "next", request)).thenReturn(page);

    assertSame(page, controller.list("raw-hosted", "next", request));
    assertNull(controller.get("asset-id", request));
    assertEquals(HttpStatus.NO_CONTENT, controller.delete("asset-id", request).getStatusCode());
    verify(service).get("asset-id", request);
    verify(service).delete("asset-id", request);

    assertEquals(HttpStatus.UNPROCESSABLE_ENTITY,
        controller.invalidAssetId(null).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST, controller.invalidSearch(null).getStatusCode());
    assertEquals(HttpStatus.NOT_FOUND, controller.notFound(null).getStatusCode());
    assertEquals(HttpStatus.METHOD_NOT_ALLOWED,
        controller.unsupportedDelete(null).getStatusCode());
  }
}
