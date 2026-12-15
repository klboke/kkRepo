package com.github.klboke.kkrepo.server.ansible;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class AnsibleGalaxyDocumentsTest {
  @Test
  void acceptsOnlyNonNegativeWholeArtifactSizes() {
    assertNull(AnsibleGalaxyDocuments.nonNegativeLong(null));
    assertEquals(0L, AnsibleGalaxyDocuments.nonNegativeLong(0));
    assertEquals(4294967296L, AnsibleGalaxyDocuments.nonNegativeLong(4294967296L));
    for (Object size : List.of("12", -1, 0.5)) {
      assertThrows(AnsibleGalaxyExceptions.BadUpstream.class,
          () -> AnsibleGalaxyDocuments.nonNegativeLong(size));
    }
  }

  @Test
  void rejectsUnexpectedMetadataAndDependencyShapes() {
    for (Object metadata : List.of(123, Map.of("dependencies", List.of("example.test")))) {
      assertThrows(AnsibleGalaxyExceptions.BadUpstream.class,
          () -> AnsibleGalaxyDocuments.projectProxyDocument("1.2.3", Map.of("metadata", metadata)));
    }
  }

  @Test
  void retainsOnlyVersionsAndTheNextLinkAcrossPageLayouts() throws IOException {
    var page = readVersions("""
        {"results":[{"version":"1.2.3","extra":[1,2]}],"ignored":{},"next":"/page/2"}
        """);
    assertEquals(Map.of("data", List.of(Map.of("version", "1.2.3")),
        "links", Map.of("next", "/page/2")), page);
    assertEquals(page, readVersions("""
        {"data":[{"version":"1.2.3"}],"links":{"next":"/page/2","prev":null}}
        """));
  }

  @Test
  void rejectsMissingVersionArraysAndTrailingDocuments() {
    for (String body : List.of("[]", "{}", "{\"data\":{}}", "{\"data\":[]} {}")) {
      assertThrows(AnsibleGalaxyExceptions.BadUpstream.class, () -> readVersions(body));
    }
  }

  @Test
  void boundsCollectionMetadataBeforeProjection() {
    var dependencies = IntStream.rangeClosed(1, 2049).boxed()
        .collect(Collectors.toMap(i -> "example.collection" + i, i -> "*"));
    for (var metadata : List.of(Map.of("dependencies", dependencies),
        Map.of("authors", Collections.nCopies(65, "Example")))) {
      assertThrows(AnsibleGalaxyExceptions.BadUpstream.class,
          () -> AnsibleGalaxyDocuments.projectProxyDocument("1.2.3", Map.of("metadata", metadata)));
    }
  }

  @Test
  void rejectsNonObjectItemsWhenProjectingAnExistingPage() {
    assertThrows(AnsibleGalaxyExceptions.BadUpstream.class,
        () -> AnsibleGalaxyDocuments.projectProxyDocument("@versions", Map.of("results", List.of(1))));
  }

  private static Map<String, Object> readVersions(String json) throws IOException {
    return AnsibleGalaxyDocuments.readProjectedJsonBounded(new ObjectMapper(),
        new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)), "@versions");
  }
}
