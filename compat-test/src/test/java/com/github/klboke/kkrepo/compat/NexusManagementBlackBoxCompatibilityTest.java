package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NexusManagementBlackBoxCompatibilityTest {
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
  private static final String REPOS = "v1/repositories/";
  private static final String STORES = "v1/blobstores/";
  private String base;
  private String auth;

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void managementLifecycle(boolean reference) throws Exception {
    assumeTrue(Boolean.getBoolean("compat.management"));
    assumeTrue(reference || !Boolean.getBoolean("compat.management.referenceOnly"));
    base = (reference ? CompatDefaults.nexusBaseUrl() : CompatDefaults.nexusPlusBaseUrl()).orElseThrow();
    String user = (reference ? CompatDefaults.nexusUsername() : CompatDefaults.nexusPlusUsername()).orElseThrow();
    String password = (reference ? CompatDefaults.nexusPassword() : CompatDefaults.nexusPlusPassword()).orElseThrow();
    String credentials = "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    for (String route : List.of("v1/status", "v1/status/writable")) {
      assertTrue(get(route).isMissingNode());
    }
    // Never follow redirects with credentials or write to a pre-existing fixture.
    auth = credentials;
    assertTrue(get("v1/status/check").isObject());
    assertTrue(get("beta/status/check/cluster").get(0).has("nodeId"));
    var adminRole = get("v1/security/roles/nx-admin");
    assertEquals("default", adminRole.path("source").asText());
    assertTrue(adminRole.path("readOnly").asBoolean());
    assertEquals("ALL", get("v1/security/privileges/nx-metrics-all").at("/actions/0").asText());
    assertEquals("READ", get("v1/security/privileges/nx-repository-view-*-*-read").at("/actions/0").asText());
    String prefix = "mgmt-" + UUID.randomUUID().toString().substring(0, 12);
    String file = STORES + "file/" + prefix;
    Map<String, Object> quota = Map.of("type", "spaceUsedQuota", "limit", 10485760);
    Map<String, Object> store = Map.of("name", prefix, "path", prefix, "softQuota", quota);
    send("POST", STORES + "file", store, 204);
    var created = new java.util.ArrayDeque<String>();
    try {
      assertEquals(prefix, get(file).path("path").asText());
      assertEquals(10485760, get(file).path("softQuota").path("limit").intValue());
      assertEquals("File", named(get("v1/blobstores"), prefix).path("type").asText());
      assertFalse(get(STORES + prefix + "/quota-status").path("isViolation").asBoolean(true));
      send("PUT", file, Map.of("path", prefix, "softQuota", Map.of("type", "spaceUsedQuota", "limit", 20971520)), 204);
      assertEquals(20971520, get(file).at("/softQuota/limit").intValue());
      for (String type : List.of("hosted", "proxy", "group", "maven")) {
        String name = prefix + "-" + type;
        String recipe = type.equals("maven") ? "maven/hosted" : "raw/" + type;
        String detail = REPOS + recipe + "/" + name;
        var config = new LinkedHashMap<String, Object>();
        config.put("name", name);
        config.put("online", true);
        var storage = new LinkedHashMap<String, Object>();
        storage.put("blobStoreName", prefix);
        storage.put("strictContentTypeValidation", true);
        config.put("storage", storage);
        if (recipe.endsWith("hosted")) {
          storage.put("writePolicy", "ALLOW_ONCE");
          config.put("component", Map.of("proprietaryComponents", true));
          // A generic automation template may include these proxy-only fields on hosted writes.
          config.put("replication", Map.of("preemptivePullEnabled", true));
          config.put("firewall", Map.of("mode", "QUARANTINE"));
        }
        if (type.equals("maven")) {
          config.put("maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "STRICT"));
        } else {
          config.put("raw", Map.of("contentDisposition", "ATTACHMENT"));
        }
        if (type.equals("proxy")) {
          config.put("proxy", Map.of("remoteUrl", "https://example.org/", "contentMaxAge", 5, "metadataMaxAge", 8));
          config.put("negativeCache", Map.of("enabled", true, "timeToLive", 17));
          config.put("httpClient", Map.of("blocked", true, "autoBlock", true));
        }
        if (type.equals("group")) {
          config.put("group", Map.of("memberNames", List.of(prefix + "-hosted", prefix + "-proxy")));
        }
        send("POST", REPOS + recipe, config, 201);
        created.push(name);
        var summary = get(REPOS + name);
        assertEquals(type.equals("maven") ? "maven2" : "raw", summary.path("format").asText());
        assertEquals(base + "/repository/" + name, summary.path("url").asText());
        assertEquals(summary.get("type"), named(get("v1/repositories"), name).get("type"));
        var settings = get(detail);
        assertEquals(prefix, settings.at("/storage/blobStoreName").asText());
        var listed = named(get("v1/repositorySettings"), name);
        assertEquals(settings.get("storage"), listed.get("storage"));
        if (recipe.endsWith("hosted")) {
          assertTrue(settings.at("/component/proprietaryComponents").asBoolean());
          assertEquals(settings.get("component"), listed.get("component"));
          assertFalse(settings.has("replication"));
          assertFalse(settings.has("firewall"));
          config.remove("component");
        }
        if (type.equals("group")) assertEquals(prefix + "-proxy", settings.at("/group/memberNames/1").asText());
        if (type.equals("proxy") || type.equals("group")) {
          send("POST", REPOS + name + "/invalidate-cache", null, 204);
        }
        if (type.equals("proxy")) {
          assertEquals(17, settings.at("/negativeCache/timeToLive").asInt());
          assertTrue(settings.at("/httpClient/blocked").asBoolean());
        }
        if (type.equals("maven")) {
          assertEquals("RELEASE", settings.at("/maven/versionPolicy").asText());
          send("GET", REPOS + "maven/proxy/" + name, null, 404);
        }
        config.put("online", false);
        send("PUT", detail, config, 204);
        var updated = get(detail);
        assertFalse(updated.path("online").asBoolean(true));
        if (recipe.endsWith("hosted")) {
          assertFalse(updated.at("/component/proprietaryComponents").asBoolean(true));
          assertFalse(updated.has("replication"));
          assertFalse(updated.has("firewall"));
        }
      }
      String ansible = prefix + "-ansible";
      String hosted = REPOS + "ansiblegalaxy/hosted";
      send("POST", hosted, Map.of("name", ansible, "online", true,
          "storage", Map.of("blobStoreName", prefix, "strictContentTypeValidation", true, "writePolicy", "ALLOW"),
          "component", Map.of("proprietaryComponents", true)), 201);
      created.push(ansible);
      assertTrue(get(hosted + "/" + ansible).path("component").isNull());
      assertTrue(named(get("v1/repositorySettings"), ansible).path("component").isNull());
    } finally {
      while (!created.isEmpty()) {
        String name = created.pop();
        send("DELETE", REPOS + name, null, 204);
        send("GET", REPOS + name, null, 404);
      }
      send("DELETE", STORES + prefix, null, 204);
      send("GET", file, null, 404);
    }
  }

  private static JsonNode named(JsonNode array, String name) {
    for (JsonNode element : array) if (name.equals(element.path("name").asText())) return element;
    return fail("Missing " + name);
  }

  private JsonNode get(String path) throws Exception {
    return send("GET", path, null, 200);
  }

  private JsonNode send(String method, String path, Object body, int expected) throws Exception {
    var request = HttpRequest.newBuilder(URI.create(base + "/service/rest/" + path))
        .timeout(Duration.ofSeconds(40)).header("Accept", "application/json");
    if (auth != null) request.header("Authorization", auth);
    if (body != null) request.header("Content-Type", "application/json");
    var response = HTTP.send(request.method(method, body == null ? HttpRequest.BodyPublishers.noBody()
        : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(), HttpResponse.BodyHandlers.ofString());
    assertEquals(expected, response.statusCode(), method + " " + path);
    if (expected == 204 || expected == 201) assertTrue(response.body().isBlank(), path);
    return response.body().isBlank() || expected >= 400 ? JSON.missingNode() : JSON.readTree(response.body());
  }
}
