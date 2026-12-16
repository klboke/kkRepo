package com.github.klboke.kkrepo.server.swift;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Collections;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SwiftPublicationMetadataTest {
  private final SwiftPublicationMetadata metadata = new SwiftPublicationMetadata(new ObjectMapper());

  @Test
  void validatesPublicationTimeAndRetainsTheFirstDisplayUrlForEachRepository() {
    var values = metadata.validate("""
        {
          "readmeURL": "https://example.org/guide?lang=en&version=2",
          "originalPublicationTime": "2025-11-10T09:30:00+08:00",
          "author": {"name":"Example","email":"author@example.org","url":"https://example.org/about"},
          "repositoryURLs": ["https://EXAMPLE.org/a/../library/", "https://example.org/library"]
        }
        """);
    var urls = SwiftPublicationMetadata.repositoryUrls(values);
    assertEquals(1, urls.size());
    assertEquals("https://example.org/library", urls.getFirst().normalizedUrl());
    assertEquals("https://EXAMPLE.org/a/../library/", urls.getFirst().displayUrl());
    assertEquals(values, metadata.readStored(metadata.writeJson(values)));
  }

  @ParameterizedTest
  @ValueSource(strings = {
      "{\"repositoryURLs\":\"https://example.org/pkg\"}",
      "{\"repositoryURLs\":[\"file:///local\"]}",
      "{\"repositoryURLs\":[\"https://example.org/pkg#v1\"]}",
      "{\"originalPublicationTime\":123}",
      "{\"originalPublicationTime\":\"2025-11-10\"}",
      "{\"author\":{\"name\":\"Example\",\"organization\":1}}",
      "{\"author\":{\"name\":\"Example\",\"url\":false}}",
      "{\"author\":{\"name\":\"Example\",\"email\":\"invalid\"}}",
      "{\"repositoryURLs\":[\" \"]}",
      "{\"readmeURL\":\"https://example.org/docs?lang=en&api-key=value\"}",
      "{\"licenseURL\":\"relative/path\"}"
  })
  void rejectsMalformedPublicationFields(String json) {
    assertThrows(SwiftExceptions.UnprocessableEntity.class, () -> metadata.validate(json));
  }

  @Test
  void countsSubmittedUrlsBeforeNormalizingDuplicates() throws Exception {
    String json = new ObjectMapper().writeValueAsString(
        Map.of("repositoryURLs", Collections.nCopies(101, "https://example.org/pkg")));
    assertThrows(SwiftExceptions.UnprocessableEntity.class, () -> metadata.validate(json));
  }

  @Test
  void distinguishesStoredMetadataFailuresFromInvalidSubmissions() {
    assertEquals(Map.of(), metadata.readStored("  "));
    assertThrows(IllegalStateException.class, () -> metadata.readStored("{"));
    assertThrows(SwiftExceptions.UnprocessableEntity.class, () -> metadata.validate("{"));
  }
}
