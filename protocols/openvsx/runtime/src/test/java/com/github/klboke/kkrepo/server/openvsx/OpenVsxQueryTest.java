package com.github.klboke.kkrepo.server.openvsx;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Gallery filter criteria parsing and matching, especially the publisher-qualified
 * {@code ExtensionName} (filter 7) VS Code sends when looking up an extension without a UUID.
 */
class OpenVsxQueryTest {
  private final ObjectMapper mapper = new ObjectMapper();

  private OpenVsxQuery galleryQuery(String criteriaJson) {
    byte[] body = ("{\"filters\":[{\"criteria\":[" + criteriaJson + "]}]}")
        .getBytes(StandardCharsets.UTF_8);
    return new OpenVsxQuery(null, null, null, 18, 0, null, null, false,
        null, null, null, null).withVscodeBody(body, mapper);
  }

  @Test
  void qualifiedExtensionNameMatchesTheRightPublisherAmongHomonyms() {
    OpenVsxQuery query = galleryQuery("{\"filterType\":7,\"value\":\"acme.demo\"}");

    // Two publishers both publish an extension called `demo`; installing by name must
    // select the intended one instead of silently dropping every candidate.
    assertTrue(query.matches("acme", "demo", "1.0.0"));
    assertFalse(query.matches("other", "demo", "1.0.0"));
  }

  @Test
  void bareExtensionNameStillMatchesEveryPublisher() {
    OpenVsxQuery query = galleryQuery("{\"filterType\":7,\"value\":\"demo\"}");

    assertTrue(query.matches("acme", "demo", "1.0.0"));
    assertTrue(query.matches("other", "demo", "1.0.0"));
  }

  @Test
  void qualifiedNameMatchingIsCaseInsensitive() {
    OpenVsxQuery query = galleryQuery("{\"filterType\":7,\"value\":\"Acme.Demo\"}");

    assertTrue(query.matches("acme", "demo", "1.0.0"));
  }

  @Test
  void nameFilterStillAndsWithNamespaceFilter() {
    OpenVsxQuery query = galleryQuery(
        "{\"filterType\":6,\"value\":\"acme\"},{\"filterType\":7,\"value\":\"other.demo\"}");

    // The name criterion disqualifies the candidate even though the namespace matches.
    assertFalse(query.matches("acme", "demo", "1.0.0"));
  }

  @Test
  void versionAndIdFiltersKeepTheirSemantics() {
    OpenVsxQuery byId = galleryQuery("{\"filterType\":4,\"value\":\"acme.demo\"}");
    assertTrue(byId.matches("acme", "demo", "1.0.0"));
    assertFalse(byId.matches("acme", "other", "1.0.0"));

    OpenVsxQuery byUuid = galleryQuery("{\"filterType\":4,\"value\":\""
        + OpenVsxExtensionView.galleryId("acme", "demo") + "\"}");
    assertTrue(byUuid.matches("acme", "demo", "1.0.0"));
    assertFalse(byUuid.matches("other", "demo", "1.0.0"));

    OpenVsxQuery byNameAndVersion = new OpenVsxQuery(null, null, null, 18, 0, null, null, false,
        null, List.of("demo"), "1.0.0", null);
    assertFalse(byNameAndVersion.matches("acme", "demo", "2.0.0"));
    assertTrue(byNameAndVersion.matches("acme", "demo", "1.0.0"));
  }
}
