package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** Black-box compatibility checks for Nexus 3 asset management endpoints. */
class NexusAssetManagementBlackBoxCompatibilityTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final HttpClient HTTP = HttpClient.newBuilder()
      .connectTimeout(Duration.ofSeconds(20))
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build();

  @Test
  void readOnlySearchAndMalformedAssetIdMatchNexusWhenConfigured() throws Exception {
    String referenceBase = CompatDefaults.nexusBaseUrl().orElse(null);
    String candidateBase = CompatDefaults.nexusPlusBaseUrl().orElse(null);
    assumeTrue(referenceBase != null && candidateBase != null,
        "Set NEXUS_COMPAT_BASE_URL and KKREPO_COMPAT_BASE_URL to run asset compatibility");

    String missingRepository = "kkrepo-asset-missing-" + System.nanoTime();
    String searchPath = "/service/rest/v1/search/assets?repository="
        + URLEncoder.encode(missingRepository, StandardCharsets.UTF_8);
    Exchange referenceSearch = send(referenceBase + searchPath);
    Exchange candidateSearch = send(candidateBase + searchPath);
    assertEquals(referenceSearch.status(), candidateSearch.status(), "missing repository search status");
    assertEquals(200, candidateSearch.status(), "missing repository search should return an empty page");
    assertEmptyPage(referenceSearch.body());
    assertEmptyPage(candidateSearch.body());

    String componentSearchPath = "/service/rest/v1/search?repository="
        + URLEncoder.encode(missingRepository, StandardCharsets.UTF_8);
    Exchange referenceComponents = send(referenceBase + componentSearchPath);
    Exchange candidateComponents = send(candidateBase + componentSearchPath);
    assertEquals(referenceComponents.status(), candidateComponents.status(),
        "missing repository component search status");
    assertEquals(200, candidateComponents.status(), "missing repository component search should return an empty page");
    assertEmptyPage(referenceComponents.body());
    assertEmptyPage(candidateComponents.body());

    String malformedPath = "/service/rest/v1/assets/not-a-valid-id";
    Exchange referenceMalformed = send(referenceBase + malformedPath);
    Exchange candidateMalformed = send(candidateBase + malformedPath);
    assertEquals(referenceMalformed.status(), candidateMalformed.status(), "malformed asset id status");
    assertEquals(422, candidateMalformed.status(), "malformed asset id should be rejected");
  }

  @Test
  void rawUploadSearchGetDownloadDeleteRoundTripMatchesNexusWhenExplicitlyEnabled()
      throws Exception {
    assumeTrue(writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run asset write/delete compatibility");
    Endpoint reference = Endpoint.referenceEndpoint();
    Endpoint candidate = Endpoint.candidateEndpoint();
    String repository = setting(
        "compat.asset.rawRepository", "COMPAT_ASSET_RAW_REPOSITORY").orElse(null);
    assumeTrue(repository != null && !repository.isBlank(),
        "Set COMPAT_ASSET_RAW_REPOSITORY to the same disposable Raw hosted repository on both endpoints");
    assertTrue(repositoryReady(reference, repository) && repositoryReady(candidate, repository),
        "Create the same dedicated Raw hosted repository on both endpoints before running writes");

    String suffix = Long.toUnsignedString(System.nanoTime());
    String directory = "nexus-asset-compat/" + suffix;
    String filename = "artifact-" + suffix + ".txt";
    String path = directory + "/" + filename;
    byte[] payload = ("Nexus asset API compatibility fixture " + suffix + "\n")
        .getBytes(StandardCharsets.UTF_8);
    String referenceId = null;
    String candidateId = null;
    try {
      assertEquals(204, upload(reference, repository, directory, filename, payload).status(),
          "reference Raw multipart upload");
      assertEquals(204, upload(candidate, repository, directory, filename, payload).status(),
          "candidate Raw multipart upload");

      JsonNode referenceAsset = awaitAssetByPath(reference, repository, null, path);
      JsonNode candidateAsset = awaitAssetByPath(candidate, repository, null, path);
      referenceId = requiredText(referenceAsset, "id");
      candidateId = requiredText(candidateAsset, "id");
      assertAsset(reference, referenceAsset, repository, path, payload);
      assertAsset(candidate, candidateAsset, repository, path, payload);

      JsonNode referenceGet = json(send(reference.request(
          "/service/rest/v1/assets/" + encodeSegment(referenceId)).GET()).body());
      JsonNode candidateGet = json(send(candidate.request(
          "/service/rest/v1/assets/" + encodeSegment(candidateId)).GET()).body());
      assertAsset(reference, referenceGet, repository, path, payload);
      assertAsset(candidate, candidateGet, repository, path, payload);
      assertDetailAsset(referenceGet, "raw");
      assertDetailAsset(candidateGet, "raw");
      assertEquals(requiredText(referenceGet, "contentType"), requiredText(candidateGet, "contentType"));
      assertEquals(requiredText(referenceGet, "blobStoreName"), requiredText(candidateGet, "blobStoreName"));

      assertDownload(reference, referenceGet, payload);
      assertDownload(candidate, candidateGet, payload);
      assertHead(reference, referenceGet);
      assertHead(candidate, candidateGet);

      assertEquals(204, send(reference.request(
          "/service/rest/v1/assets/" + encodeSegment(referenceId))
          .DELETE()).status(), "reference asset delete");
      referenceId = null;
      assertEquals(204, send(candidate.request(
          "/service/rest/v1/assets/" + encodeSegment(candidateId))
          .DELETE()).status(), "candidate asset delete");
      candidateId = null;

      assertEquals(404, send(reference.request(
          "/service/rest/v1/assets/" + encodeSegment(requiredText(referenceAsset, "id")))
          .GET()).status(), "reference GET after delete");
      assertEquals(404, send(candidate.request(
          "/service/rest/v1/assets/" + encodeSegment(requiredText(candidateAsset, "id")))
          .GET()).status(), "candidate GET after delete");
      awaitAssetMissingByPath(reference, repository, null, path);
      awaitAssetMissingByPath(candidate, repository, null, path);
    } finally {
      deleteQuietly(reference, referenceId);
      deleteQuietly(candidate, candidateId);
    }
  }

  @Test
  void mavenNameSearchUsesComponentNameInsteadOfAssetPathWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run Maven asset name compatibility");
    Endpoint reference = Endpoint.referenceEndpoint();
    Endpoint candidate = Endpoint.candidateEndpoint();
    String repository = setting(
        "compat.asset.mavenRepository", "COMPAT_ASSET_MAVEN_REPOSITORY")
        .orElse("maven-releases");
    try (MavenRepositoryBlackBoxCompatibilityTest.ReleaseDeployment deployment =
        MavenRepositoryBlackBoxCompatibilityTest.deployReleaseFixture(
            repository,
            reference.baseUrl(),
            CompatDefaults.nexusUsername().orElseThrow(),
            CompatDefaults.nexusPassword().orElseThrow(),
            candidate.baseUrl(),
            CompatDefaults.nexusPlusUsername().orElseThrow(),
            CompatDefaults.nexusPlusPassword().orElseThrow())) {
      String artifactName = deployment.artifactId();
      String path = deployment.jarPath();
      JsonNode referenceAsset = awaitAssetByPath(reference, repository, artifactName, path);
      JsonNode candidateAsset = awaitAssetByPath(candidate, repository, artifactName, path);
      assertPath(reference, referenceAsset, path);
      assertPath(candidate, candidateAsset, path);
      assertTrue(!artifactName.equals(path), "component name must differ from the asset path");
    }
  }

  @Test
  void mavenComponentSearchMatchesNexusWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(),
        "Set COMPAT_WRITE_ENABLED=true to run Maven component search compatibility");
    Endpoint reference = Endpoint.referenceEndpoint();
    Endpoint candidate = Endpoint.candidateEndpoint();
    String repository = setting(
        "compat.asset.mavenRepository", "COMPAT_ASSET_MAVEN_REPOSITORY")
        .orElse("maven-releases");
    try (MavenRepositoryBlackBoxCompatibilityTest.ReleaseDeployment deployment =
        MavenRepositoryBlackBoxCompatibilityTest.deployReleaseFixture(
            repository,
            reference.baseUrl(),
            CompatDefaults.nexusUsername().orElseThrow(),
            CompatDefaults.nexusPassword().orElseThrow(),
            candidate.baseUrl(),
            CompatDefaults.nexusPlusUsername().orElseThrow(),
            CompatDefaults.nexusPlusPassword().orElseThrow())) {
      String group = "com.github.klboke.compat";
      String path = "/service/rest/v1/search?repository=" + query(repository)
          + "&format=maven2&group=" + query(group)
          + "&name=" + query(deployment.artifactId())
          + "&version=" + query(deployment.version());
      JsonNode referencePage = awaitComponentPage(reference, path);
      JsonNode candidatePage = awaitComponentPage(candidate, path);
      for (JsonNode page : List.of(referencePage, candidatePage)) {
        assertEquals(1, page.path("items").size(), "exactly one component: " + page);
        assertTrue(page.path("continuationToken").isNull(), "single page: " + page);
        JsonNode component = page.path("items").get(0);
        assertFalse(requiredText(component, "id").isBlank());
        assertEquals(repository, requiredText(component, "repository"));
        assertEquals("maven2", requiredText(component, "format"));
        assertEquals(group, requiredText(component, "group"));
        assertEquals(deployment.artifactId(), requiredText(component, "name"));
        assertEquals(deployment.version(), requiredText(component, "version"));
      }
      assertTrue(componentAssetPaths(reference, referencePage).contains(deployment.jarPath()),
          "reference component lists the jar: " + referencePage);
      assertTrue(componentAssetPaths(candidate, candidatePage).contains(deployment.jarPath()),
          "candidate component lists the jar: " + candidatePage);
    }
  }

  /** A group lists the assets of its members under its own name. */
  @Test
  void populatedGroupListsMemberAssetsLikeNexusWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run group listing compatibility");
    String name = "asset-group-" + System.nanoTime();
    for (Endpoint endpoint : List.of(Endpoint.referenceEndpoint(), Endpoint.candidateEndpoint())) {
      List<String> members = List.of(name + "-a", name + "-b");
      try {
        for (String member : members) {
          createRepository(endpoint, "maven/hosted", """
              {"name":"%s","online":true,
               "storage":{"blobStoreName":"default","strictContentTypeValidation":false,"writePolicy":"ALLOW"},
               "maven":{"versionPolicy":"RELEASE","layoutPolicy":"PERMISSIVE"}}
              """.formatted(member));
          putPoms(List.of(endpoint), member, "compat.group", List.of("shared", member));
        }
        createRepository(endpoint, "maven/group", """
            {"name":"%s","online":true,
             "storage":{"blobStoreName":"default","strictContentTypeValidation":false},
             "group":{"memberNames":["%s","%s"]}}
            """.formatted(name, members.get(0), members.get(1)));

        // Read each file through the group, so that the result does not depend on the Nexus version.
        for (String artifact : List.of("shared", members.get(0), members.get(1))) {
          assertEquals(200, send(endpoint.request(
              contentPath(name, pomPath("compat.group", artifact))).GET()).status(), endpoint.baseUrl());
        }
        Set<String> poms = new java.util.TreeSet<>();
        for (JsonNode item : listAssets(endpoint, name)) {
          assertEquals(name, requiredText(item, "repository"));
          assertTrue(requiredText(item, "downloadUrl").contains("/repository/" + name + "/"), item.toString());
          assertEquals(200, send(endpoint.absolute(requiredText(item, "downloadUrl")).GET()).status());
          assertEquals(200, send(endpoint.request(
              "/service/rest/v1/assets/" + encodeSegment(requiredText(item, "id"))).GET()).status());
          String path = comparablePath(endpoint, requiredText(item, "path"));
          if (path.endsWith(".pom")) {
            poms.add(path);
          }
        }
        assertEquals(java.util.stream.Stream.of("shared", members.get(0), members.get(1))
                .map(artifact -> pomPath("compat.group", artifact)).sorted().toList(),
            List.copyOf(poms), endpoint.baseUrl());
      } finally {
        deleteRepositories(endpoint, List.of(name, members.get(0), members.get(1)));
      }
    }
  }

  @Test
  void deletionOfTheLastNpmVersionRemovesThePackageLikeNexusWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run npm asset deletion compatibility");
    String repository = "asset-npm-" + System.nanoTime();
    for (Endpoint endpoint : List.of(Endpoint.referenceEndpoint(), Endpoint.candidateEndpoint())) {
      try {
        createNpmRepository(endpoint, repository);
        for (String version : List.of("1.0.0", "2.0.0")) {
          publishNpm(endpoint, repository, version);
        }

        assertEquals(204, deleteTarball(endpoint, repository, "1.0.0"), endpoint.baseUrl());
        Exchange packument = send(endpoint.request("/repository/" + repository + "/demo").GET());
        assertEquals(200, packument.status(), endpoint.baseUrl());
        assertEquals(List.of("2.0.0"), fieldNames(json(packument.body()).path("versions")), endpoint.baseUrl());
        assertEquals(1, tarballs(endpoint, repository).size(), endpoint.baseUrl());

        publishNpm(endpoint, repository, "3.0.0");
        assertEquals(204, deleteTarball(endpoint, repository, "3.0.0"), endpoint.baseUrl());
        assertNpmLatest(endpoint, repository, "2.0.0");

        assertEquals(204, deleteTarball(endpoint, repository, "2.0.0"), endpoint.baseUrl());
        assertEquals(404, send(endpoint.request("/repository/" + repository + "/demo").GET()).status(),
            endpoint.baseUrl());
        assertEquals(0, listAssets(endpoint, repository).size(), endpoint.baseUrl());
      } finally {
        deleteRepositories(endpoint, List.of(repository));
      }
    }
  }

  @Test
  void npmAssetDeletionRestoresLatestFromStableVersionsFirstWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run npm latest compatibility");
    Endpoint reference = Endpoint.referenceEndpoint();
    int minor = nexusMinorVersion(reference);
    String repository = "asset-npm-latest-" + System.nanoTime();
    for (Endpoint endpoint : List.of(reference, Endpoint.candidateEndpoint())) {
      // Older references such as 3.75.1 can select a prerelease over an available release.
      if (endpoint.reference() && minor < 92) continue;
      try {
        createNpmRepository(endpoint, repository);
        for (String version : List.of("1.0.0", "1.0.0-zzz", "2.0.0")) {
          publishNpm(endpoint, repository, version);
        }
        assertEquals(204, deleteTarball(endpoint, repository, "2.0.0"), endpoint.baseUrl());
        assertNpmLatest(endpoint, repository, "1.0.0");

        for (String version : List.of("3.0.0-beta.11", "3.0.0-beta.2", "2.1.0")) {
          publishNpm(endpoint, repository, version);
        }
        assertEquals(204, deleteTarball(endpoint, repository, "2.1.0"), endpoint.baseUrl());
        assertNpmLatest(endpoint, repository, "1.0.0");

        // Nexus 3.92 and 3.94 leave latest unset here. Follow 3.97 for prerelease-only packages.
        if (!endpoint.reference() || minor >= 97) {
          assertEquals(204, deleteTarball(endpoint, repository, "1.0.0"), endpoint.baseUrl());
          assertNpmLatest(endpoint, repository, "3.0.0-beta.11");
        }
      } finally {
        deleteRepositories(endpoint, List.of(repository));
      }
    }
  }

  private static void createNpmRepository(Endpoint endpoint, String repository) throws Exception {
    createRepository(endpoint, "npm/hosted", """
        {"name":"%s","online":true,
         "storage":{"blobStoreName":"default","strictContentTypeValidation":false,"writePolicy":"ALLOW"}}
        """.formatted(repository));
  }

  private static void assertNpmLatest(Endpoint endpoint, String repository, String expected) throws Exception {
    Exchange result = send(endpoint.request("/repository/" + repository + "/demo").GET());
    assertEquals(200, result.status(), endpoint.baseUrl());
    assertEquals(expected, json(result.body()).path("dist-tags").path("latest").asText(), endpoint.baseUrl());
  }

  /** An old ID gives 404 and keeps the content that was published again at the same path. */
  @Test
  void deletionWithAnOldIdKeepsARepublishedAssetLikeNexusWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run stale asset ID compatibility");
    String name = "asset-stale-" + System.nanoTime();
    String storage = "\"online\":true,\"storage\":{\"blobStoreName\":\"default\","
        + "\"strictContentTypeValidation\":false,\"writePolicy\":\"ALLOW\"}";
    Endpoint candidate = Endpoint.candidateEndpoint();
    for (Endpoint endpoint : List.of(Endpoint.referenceEndpoint(), candidate)) {
      try {
        createRepository(endpoint, "npm/hosted", "{\"name\":\"" + name + "-npm\"," + storage + "}");
        createRepository(endpoint, "maven/hosted", "{\"name\":\"" + name + "-maven\"," + storage
            + ",\"maven\":{\"versionPolicy\":\"RELEASE\",\"layoutPolicy\":\"PERMISSIVE\"}}");
        for (boolean npm : List.of(true, false)) {
          String repository = name + (npm ? "-npm" : "-maven");
          String path = npm ? "demo/-/demo-1.0.0.tgz" : pomPath("compat.stale", "demo");
          for (int round = 0; round < 8; round++) {
            republish(endpoint, repository, npm);
            JsonNode asset = listAssets(endpoint, repository).stream()
                .filter(item -> item.path("path").asText().endsWith(path)).findFirst().orElseThrow();
            HttpRequest delete = endpoint.request(
                "/service/rest/v1/assets/" + encodeSegment(requiredText(asset, "id"))).DELETE().build();
            // kkRepo gets the requests at the same time. They race with each other and the publication.
            var deletes = new ArrayList<java.util.concurrent.CompletableFuture<Integer>>();
            for (int i = 0; i < (endpoint == candidate ? 6 : 1); i++) {
              deletes.add(HTTP.sendAsync(delete, HttpResponse.BodyHandlers.ofByteArray())
                  .thenApply(HttpResponse::statusCode));
            }
            java.util.concurrent.CompletableFuture.anyOf(deletes.toArray(
                java.util.concurrent.CompletableFuture[]::new)).get();
            republish(endpoint, repository, npm);
            List<Integer> statuses = new ArrayList<>();
            for (var response : deletes) {
              statuses.add(response.get());
            }
            String label = endpoint.baseUrl() + " " + repository + " round " + round + " " + statuses;
            assertTrue(statuses.stream().allMatch(status -> status == 204 || status == 404), label);
            assertEquals(1L, statuses.stream().filter(status -> status == 204).count(), label);
            JsonNode replacement = listAssets(endpoint, repository).stream()
                .filter(item -> item.path("path").asText().endsWith(path)).findFirst().orElseThrow();
            assertNotEquals(requiredText(asset, "id"), requiredText(replacement, "id"), label);
            assertEquals(404, HTTP.send(delete, HttpResponse.BodyHandlers.discarding()).statusCode(), label);
            assertEquals(200, send(endpoint.request(contentPath(repository, path)).GET()).status(), label);
          }
        }
      } finally {
        deleteRepositories(endpoint, List.of(name + "-npm", name + "-maven"));
      }
    }
  }

  private static void republish(Endpoint endpoint, String repository, boolean npm) throws Exception {
    if (npm) {
      publishNpm(endpoint, repository, "1.0.0");
    } else {
      putPoms(List.of(endpoint), repository, "compat.stale", List.of("demo"));
    }
  }

  private static void publishNpm(Endpoint endpoint, String repository, String version) throws Exception {
    byte[] content = ("tarball " + version).getBytes(StandardCharsets.UTF_8);
    String file = "demo-" + version + ".tgz";
    String body = """
        {"_id":"demo","name":"demo","dist-tags":{"latest":"%1$s"},
         "versions":{"%1$s":{"name":"demo","version":"%1$s","dist":{"shasum":"%2$s",
           "tarball":"%3$s/repository/%4$s/demo/-/%5$s"}}},
         "_attachments":{"%5$s":{"content_type":"application/octet-stream","data":"%6$s","length":%7$d}}}
        """.formatted(version, digest("SHA-1", content), endpoint.baseUrl(), repository, file,
        Base64.getEncoder().encodeToString(content), content.length);
    Exchange published = send(endpoint.request("/repository/" + repository + "/demo")
        .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(body)));
    assertEquals(2, published.status() / 100, "publish " + version + " at " + endpoint.baseUrl());
  }

  private static int deleteTarball(Endpoint endpoint, String repository, String version) throws Exception {
    JsonNode tarball = tarballs(endpoint, repository).stream()
        .filter(item -> item.path("path").asText().endsWith("-" + version + ".tgz")).findFirst().orElseThrow();
    return send(endpoint.request(
        "/service/rest/v1/assets/" + encodeSegment(requiredText(tarball, "id"))).DELETE()).status();
  }

  private static List<JsonNode> tarballs(Endpoint endpoint, String repository) throws Exception {
    return listAssets(endpoint, repository).stream()
        .filter(item -> item.path("path").asText().endsWith(".tgz")).toList();
  }

  private static List<JsonNode> listAssets(Endpoint endpoint, String repository) throws Exception {
    Exchange response = send(endpoint.request(
        "/service/rest/v1/assets?repository=" + query(repository)).GET());
    assertEquals(200, response.status(), "asset list at " + endpoint.baseUrl());
    List<JsonNode> items = new ArrayList<>();
    json(response.body()).path("items").forEach(items::add);
    return items;
  }

  private static List<String> fieldNames(JsonNode object) {
    List<String> names = new ArrayList<>();
    object.fieldNames().forEachRemaining(names::add);
    return names;
  }

  private static void createRepository(Endpoint endpoint, String recipe, String body) throws Exception {
    Exchange created = send(endpoint.request("/service/rest/v1/repositories/" + recipe)
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)));
    assertEquals(201, created.status(), recipe + " at " + endpoint.baseUrl());
  }

  private static void deleteRepositories(Endpoint endpoint, List<String> names) throws Exception {
    for (String name : names) {
      send(endpoint.request("/service/rest/v1/repositories/" + encodeSegment(name)).DELETE());
    }
  }

  private static final List<String> KEYWORD_NAMES = List.of(
      "Tool", "tool", "toolbox", "acme", "acme-widget", "widget", "go", "alpha", "beta", "gamma");

  /** Keyword results of Nexus 3.70.1 that kkRepo returns too. */
  private static final Map<String, List<String>> SHARED_KEYWORD_RESULTS = Map.of(
      "tool", List.of("Tool", "tool"),
      "TOOL", List.of("Tool", "tool"),
      "tool*", List.of("Tool", "tool", "toolbox"),
      "acme-widget*", List.of("acme-widget"),
      "acme", List.of("acme", "acme-widget"),
      "go", List.of("go"),
      "g*", List.of("gamma", "go"),
      "1.0", KEYWORD_NAMES);

  /**
   * Ten coordinates of one unique group. The only difference is how the words of one keyword
   * combine: Nexus requires one of them, kkRepo all of them.
   */
  @Test
  void mavenKeywordSearchMatchesNexusWordsWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run Maven keyword search compatibility");
    String repository = setting(
        "compat.asset.mavenRepository", "COMPAT_ASSET_MAVEN_REPOSITORY")
        .orElse("maven-releases");
    Endpoint reference = Endpoint.referenceEndpoint();
    Endpoint candidate = Endpoint.candidateEndpoint();
    // Later Nexus releases search their SQL datastore with other keyword rules.
    boolean elasticsearchReference = elasticsearchNexus(reference);
    String group = "compat.q" + Long.toUnsignedString(System.nanoTime(), 36);
    try {
      putPoms(List.of(reference, candidate), repository, group, KEYWORD_NAMES);
      for (Endpoint endpoint : elasticsearchReference ? List.of(reference, candidate) : List.of(candidate)) {
        assertKeywordNames(endpoint, repository, group, null, KEYWORD_NAMES);
        for (Map.Entry<String, List<String>> expected : SHARED_KEYWORD_RESULTS.entrySet()) {
          assertKeywordNames(endpoint, repository, group, expected.getKey(), expected.getValue());
        }
      }
      assertKeywordNames(candidate, repository, group, "acme-widget", List.of("acme-widget"));
      if (elasticsearchReference) {
        assertKeywordNames(reference, repository, group, "acme-widget", List.of("acme", "acme-widget", "widget"));
      }
    } finally {
      deletePoms(List.of(reference, candidate), repository, group, KEYWORD_NAMES);
    }
  }

  /** The repository listing and the filtered search both compare {@code name} case-sensitively. */
  @Test
  void mavenAssetSearchByNameIsCaseSensitiveLikeNexusWhenWriteEnabled() throws Exception {
    assumeTrue(writeEnabled(), "Set COMPAT_WRITE_ENABLED=true to run Maven asset name compatibility");
    String repository = setting(
        "compat.asset.mavenRepository", "COMPAT_ASSET_MAVEN_REPOSITORY")
        .orElse("maven-releases");
    List<Endpoint> endpoints = List.of(Endpoint.referenceEndpoint(), Endpoint.candidateEndpoint());
    String suffix = Long.toUnsignedString(System.nanoTime(), 36);
    String group = "compat.n" + suffix;
    List<String> names = List.of("tool-" + suffix, "Tool-" + suffix);
    try {
      putPoms(endpoints, repository, group, names);
      for (Endpoint endpoint : elasticsearchNexus(endpoints.getFirst()) ? endpoints : endpoints.subList(1, 2)) {
        for (String name : names) {
          String pom = pomPath(group, name);
          for (String format : List.of("", "&format=maven2")) {
            awaitAssetPaths(endpoint, "/service/rest/v1/search/assets?repository=" + query(repository)
                + "&name=" + query(name) + format, pom);
          }
        }
      }
    } finally {
      deletePoms(endpoints, repository, group, names);
    }
  }

  private static void putPoms(
      List<Endpoint> endpoints, String repository, String group, List<String> names) throws Exception {
    for (Endpoint endpoint : endpoints) {
      for (String name : names) {
        String pom = "<project><modelVersion>4.0.0</modelVersion><groupId>" + group + "</groupId><artifactId>"
            + name + "</artifactId><version>1.0</version></project>";
        Exchange stored = send(endpoint.request(contentPath(repository, pomPath(group, name)))
            .PUT(HttpRequest.BodyPublishers.ofString(pom)));
        assertTrue(stored.status() / 100 == 2,
            "PUT " + name + " at " + endpoint.baseUrl() + ": " + stored.status());
      }
    }
  }

  private static void deletePoms(
      List<Endpoint> endpoints, String repository, String group, List<String> names) throws Exception {
    for (Endpoint endpoint : endpoints) {
      for (String name : names) {
        send(endpoint.request(contentPath(repository, pomPath(group, name))).DELETE());
      }
    }
  }

  private static String contentPath(String repository, String path) {
    return "/repository/" + encodeSegment(repository) + "/" + path;
  }

  private static String pomPath(String group, String name) {
    return group.replace('.', '/') + "/" + name + "/1.0/" + name + "-1.0.pom";
  }

  /** Waits until {@code expected} is the only POM found. */
  private static void awaitAssetPaths(Endpoint endpoint, String path, String expected) throws Exception {
    List<String> found = List.of();
    for (int attempt = 0; attempt < 60; attempt++) {
      Exchange response = send(endpoint.request(path).GET());
      assertEquals(200, response.status(), "asset search status at " + endpoint.baseUrl());
      found = new ArrayList<>();
      for (JsonNode item : json(response.body()).path("items")) {
        String stored = comparablePath(endpoint, requiredText(item, "path"));
        if (stored.endsWith(".pom")) {
          found.add(stored);
        }
      }
      if (found.equals(List.of(expected))) {
        return;
      }
      Thread.sleep(500);
    }
    throw new AssertionError(path + " at " + endpoint.baseUrl() + " returned " + found);
  }

  private static boolean elasticsearchNexus(Endpoint endpoint) throws Exception {
    return nexusMinorVersion(endpoint) <= 70;
  }

  private static int nexusMinorVersion(Endpoint endpoint) throws Exception {
    String server = HTTP.send(endpoint.request("/service/rest/v1/status").GET().build(),
            HttpResponse.BodyHandlers.discarding())
        .headers().firstValue("Server").orElse("");
    Matcher version = Pattern.compile("Nexus/3\\.(\\d+)\\.").matcher(server);
    assertTrue(version.find(), "reference must report its Nexus version: " + server);
    return Integer.parseInt(version.group(1));
  }

  /** Polls because Nexus indexes components after the upload returns. */
  private static void assertKeywordNames(
      Endpoint endpoint, String repository, String group, String keyword, List<String> expected) throws Exception {
    String path = "/service/rest/v1/search?repository=" + query(repository) + "&group=" + query(group)
        + (keyword == null ? "" : "&q=" + query(keyword));
    List<String> names = List.of();
    for (int attempt = 0; attempt < 60; attempt++) {
      Exchange response = send(endpoint.request(path).GET());
      assertEquals(200, response.status(), "component search status at " + endpoint.baseUrl());
      names = new ArrayList<>();
      for (JsonNode item : json(response.body()).path("items")) {
        names.add(requiredText(item, "name"));
      }
      if (names.stream().sorted().toList().equals(expected.stream().sorted().toList())) {
        return;
      }
      Thread.sleep(500);
    }
    throw new AssertionError("q=" + keyword + " at " + endpoint.baseUrl()
        + " returned " + names + " instead of " + expected);
  }

  private static JsonNode awaitComponentPage(Endpoint endpoint, String path) throws Exception {
    byte[] lastBody = new byte[0];
    for (int attempt = 0; attempt < 120; attempt++) {
      Exchange response = send(endpoint.request(path).GET());
      assertEquals(200, response.status(), "component search status at " + endpoint.baseUrl());
      lastBody = response.body();
      JsonNode page = json(lastBody);
      if (!page.path("items").isEmpty()) {
        return page;
      }
      Thread.sleep(500);
    }
    throw new AssertionError("component search did not index " + path
        + ", endpoint=" + endpoint.baseUrl() + ", lastResponse=" + diagnosticBody(lastBody));
  }

  private static Set<String> componentAssetPaths(Endpoint endpoint, JsonNode page) {
    Set<String> paths = new HashSet<>();
    page.path("items").get(0).path("assets")
        .forEach(asset -> paths.add(comparablePath(endpoint, asset.path("path").asText())));
    return paths;
  }

  private static JsonNode awaitAssetByPath(
      Endpoint endpoint, String repository, String name, String expectedPath)
      throws Exception {
    SearchScan lastScan = null;
    for (int attempt = 0; attempt < 120; attempt++) {
      lastScan = scanSearch(endpoint, repository, name, expectedPath);
      if (lastScan.asset() != null) {
        return lastScan.asset();
      }
      Thread.sleep(500);
    }
    throw new AssertionError(
        "asset search did not index expectedPath=" + expectedPath
            + ", repository=" + repository
            + ", name=" + diagnosticName(name)
            + ", endpoint=" + endpoint.baseUrl()
            + ", lastResponse=" + diagnosticBody(lastScan.lastBody()));
  }

  private static void awaitAssetMissingByPath(
      Endpoint endpoint, String repository, String name, String expectedPath) throws Exception {
    SearchScan lastScan = null;
    for (int attempt = 0; attempt < 120; attempt++) {
      lastScan = scanSearch(endpoint, repository, name, expectedPath);
      if (lastScan.asset() == null) {
        return;
      }
      Thread.sleep(500);
    }
    throw new AssertionError(
        "asset search still returned expectedPath=" + expectedPath
            + ", repository=" + repository
            + ", name=" + diagnosticName(name)
            + ", endpoint=" + endpoint.baseUrl()
            + ", lastResponse=" + diagnosticBody(lastScan.lastBody()));
  }

  private static SearchScan scanSearch(
      Endpoint endpoint, String repository, String name, String expectedPath)
      throws Exception {
    String continuationToken = null;
    Set<String> seenTokens = new HashSet<>();
    byte[] lastBody = new byte[0];
    for (int pageNumber = 0; pageNumber < 100; pageNumber++) {
      lastBody = search(endpoint, repository, name, continuationToken);
      JsonNode page = json(lastBody);
      JsonNode items = page.path("items");
      assertTrue(items.isArray(), "search items must be an array");
      for (JsonNode item : items) {
        if (expectedPath.equals(comparablePath(endpoint, item.path("path").asText()))) {
          return new SearchScan(item, lastBody);
        }
      }
      JsonNode tokenNode = page.path("continuationToken");
      if (!tokenNode.isTextual() || tokenNode.asText().isBlank()) {
        return new SearchScan(null, lastBody);
      }
      continuationToken = tokenNode.asText();
      if (!seenTokens.add(continuationToken)) {
        throw new AssertionError(
            "asset search repeated continuationToken at " + endpoint.baseUrl());
      }
    }
    throw new AssertionError(
        "asset search exceeded 100 pages at " + endpoint.baseUrl()
            + ", lastResponse=" + diagnosticBody(lastBody));
  }

  private static String comparablePath(Endpoint endpoint, String path) {
    if (endpoint.reference() && path.startsWith("/")) {
      return path.substring(1);
    }
    return path;
  }

  private static String diagnosticName(String name) {
    return name == null ? "<none>" : name;
  }

  private static String diagnosticBody(byte[] body) {
    String value = new String(body, StandardCharsets.UTF_8);
    return value.length() <= 2_000 ? value : value.substring(0, 2_000) + "...";
  }

  private static void assertEmptyPage(byte[] body) throws Exception {
    JsonNode page = MAPPER.readTree(body);
    assertTrue(page.path("items").isArray(), "items must be an array");
    assertTrue(page.path("items").isEmpty(), "items must be empty");
    assertTrue(page.path("continuationToken").isNull(), "continuationToken must be null");
  }

  private static Exchange send(String url) throws Exception {
    HttpRequest request = HttpRequest.newBuilder(URI.create(url))
        .timeout(Duration.ofSeconds(30))
        .GET()
        .build();
    HttpResponse<byte[]> response = HTTP.send(request, HttpResponse.BodyHandlers.ofByteArray());
    return new Exchange(response.statusCode(), response.body());
  }

  private static Exchange send(HttpRequest.Builder request) throws Exception {
    HttpResponse<byte[]> response = HTTP.send(
        request.timeout(Duration.ofSeconds(60)).build(),
        HttpResponse.BodyHandlers.ofByteArray());
    return new Exchange(response.statusCode(), response.body());
  }

  private static Exchange upload(
      Endpoint endpoint,
      String repository,
      String directory,
      String filename,
      byte[] payload) throws Exception {
    Multipart multipart = new Multipart()
        .field("raw.directory", directory)
        .file("raw.asset1", filename, "text/plain", payload)
        .field("raw.asset1.filename", filename);
    return send(endpoint.request(
        "/service/rest/v1/components?repository=" + query(repository))
        .header("Content-Type", "multipart/form-data; boundary=" + multipart.boundary)
        .POST(HttpRequest.BodyPublishers.ofByteArray(multipart.body())));
  }

  private static byte[] search(
      Endpoint endpoint, String repository, String name, String continuationToken)
      throws Exception {
    StringBuilder path = new StringBuilder(
        "/service/rest/v1/search/assets?repository=" + query(repository));
    if (name != null) {
      path.append("&name=").append(query(name));
    }
    if (continuationToken != null) {
      path.append("&continuationToken=").append(query(continuationToken));
    }
    Exchange response = send(endpoint.request(path.toString()).GET());
    assertEquals(200, response.status(), "asset search status at " + endpoint.baseUrl);
    return response.body();
  }

  private static void assertAsset(
      Endpoint endpoint, JsonNode asset, String repository, String path, byte[] payload)
      throws Exception {
    assertEquals(repository, requiredText(asset, "repository"));
    assertPath(endpoint, asset, path);
    assertEquals("raw", requiredText(asset, "format"));
    assertFalse(requiredText(asset, "id").isBlank());
    assertFalse(requiredText(asset, "downloadUrl").isBlank());
    assertEquals(digest("SHA-1", payload), requiredText(asset.path("checksum"), "sha1"));
    assertEquals(digest("MD5", payload), requiredText(asset.path("checksum"), "md5"));
  }

  private static void assertPath(Endpoint endpoint, JsonNode asset, String expectedPath) {
    assertEquals(expectedPath, comparablePath(endpoint, requiredText(asset, "path")));
  }

  private static void assertDetailAsset(JsonNode asset, String format) {
    assertFalse(requiredText(asset, "contentType").isBlank());
    assertFalse(requiredText(asset, "lastModified").isBlank());
    assertTrue(asset.has("lastDownloaded"), "lastDownloaded must be present, including when null");
    assertFalse(requiredText(asset, "blobCreated").isBlank());
    assertFalse(requiredText(asset, "blobStoreName").isBlank());
    assertTrue(asset.path(format).isObject(), format + " detail attributes must be an object");
  }

  /** Use the archives already compared with Nexus by the hosted protocol tests. */
  static void assertPublishedSearchDownload(
      String base, String authorization, String repository, String format, String name, String version,
      String path, byte[] expected) throws Exception {
    Endpoint endpoint = new Endpoint(base, authorization, false);
    String filters = "?repository=" + query(repository) + "&format=" + query(format)
        + "&name=" + query(name) + "&version=" + query(version);
    for (String suffix : List.of("", "/assets")) {
      Exchange response = send(endpoint.request("/service/rest/v1/search" + suffix + filters).GET());
      assertEquals(200, response.status());
      List<JsonNode> files = new ArrayList<>();
      for (JsonNode item : json(response.body()).path("items")) {
        if (suffix.isEmpty()) item.path("assets").forEach(files::add);
        else files.add(item);
      }
      List<JsonNode> matches = files.stream().filter(file -> path.equals(file.path("path").asText())).toList();
      assertEquals(1, matches.size(), "published archive in search" + suffix + filters);
      assertDownload(endpoint, matches.getFirst(), expected);
    }
  }

  private static void assertDownload(
      Endpoint endpoint, JsonNode asset, byte[] expected) throws Exception {
    Exchange download = send(endpoint.absolute(requiredText(asset, "downloadUrl")).GET());
    assertEquals(200, download.status(), "asset download status at " + endpoint.baseUrl);
    assertEquals(HexFormat.of().formatHex(expected), HexFormat.of().formatHex(download.body()),
        "asset download body at " + endpoint.baseUrl);
  }

  private static void assertHead(Endpoint endpoint, JsonNode asset) throws Exception {
    Exchange head = send(endpoint.absolute(requiredText(asset, "downloadUrl"))
        .method("HEAD", HttpRequest.BodyPublishers.noBody()));
    assertEquals(200, head.status(), "asset HEAD status at " + endpoint.baseUrl);
  }

  private static boolean repositoryReady(Endpoint endpoint, String repository) throws Exception {
    String path = endpoint.reference
        ? "/service/rest/v1/repositories/raw/hosted/" + encodeSegment(repository)
        : "/internal/repositories/" + encodeSegment(repository);
    Exchange response = send(endpoint.request(path).GET());
    return response.status() == 200;
  }

  private static void deleteQuietly(Endpoint endpoint, String id) {
    if (id == null || id.isBlank()) {
      return;
    }
    try {
      send(endpoint.request("/service/rest/v1/assets/" + encodeSegment(id)).DELETE());
    } catch (Exception ignored) {
      // The primary assertion remains the source of failure; cleanup is best effort.
    }
  }

  private static JsonNode json(byte[] body) throws Exception {
    return MAPPER.readTree(body);
  }

  private static String requiredText(JsonNode object, String field) {
    JsonNode value = object.path(field);
    assertTrue(value.isTextual() && !value.asText().isBlank(), field + " must be non-blank text");
    return value.asText();
  }

  private static String digest(String algorithm, byte[] value) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(value));
  }

  private static String query(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8);
  }

  private static String encodeSegment(String value) {
    return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
  }

  private static boolean writeEnabled() {
    return Boolean.parseBoolean(
        setting("compat.write.enabled", "COMPAT_WRITE_ENABLED").orElse("false"));
  }

  private static Optional<String> setting(String property, String environment) {
    return CompatDefaults.setting(property, environment);
  }

  private record Endpoint(String baseUrl, String authorization, boolean reference) {
    static Endpoint referenceEndpoint() {
      return new Endpoint(
          CompatDefaults.nexusBaseUrl().orElseThrow(),
          basic(
              CompatDefaults.nexusUsername().orElseThrow(),
              CompatDefaults.nexusPassword().orElseThrow()),
          true);
    }

    static Endpoint candidateEndpoint() {
      return new Endpoint(
          CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
          basic(
              CompatDefaults.nexusPlusUsername().orElseThrow(),
              CompatDefaults.nexusPlusPassword().orElseThrow()),
          false);
    }

    HttpRequest.Builder request(String path) {
      return HttpRequest.newBuilder(URI.create(baseUrl + path))
          .header("Authorization", authorization);
    }

    HttpRequest.Builder absolute(String url) {
      return HttpRequest.newBuilder(URI.create(url))
          .header("Authorization", authorization);
    }

    private static String basic(String username, String password) {
      return "Basic " + Base64.getEncoder().encodeToString(
          (username + ":" + password).getBytes(StandardCharsets.UTF_8));
    }
  }

  private static final class Multipart {
    private final String boundary = "kkrepo-asset-" + Long.toUnsignedString(System.nanoTime());
    private final ByteArrayOutputStream output = new ByteArrayOutputStream();

    Multipart field(String name, String value) throws Exception {
      write("--" + boundary + "\r\n");
      write("Content-Disposition: form-data; name=\"" + name + "\"\r\n\r\n");
      write(value + "\r\n");
      return this;
    }

    Multipart file(String name, String filename, String contentType, byte[] body) throws Exception {
      write("--" + boundary + "\r\n");
      write("Content-Disposition: form-data; name=\"" + name
          + "\"; filename=\"" + filename + "\"\r\n");
      write("Content-Type: " + contentType + "\r\n\r\n");
      output.write(body);
      write("\r\n");
      return this;
    }

    byte[] body() throws Exception {
      write("--" + boundary + "--\r\n");
      return output.toByteArray();
    }

    private void write(String value) throws Exception {
      output.write(value.getBytes(StandardCharsets.UTF_8));
    }
  }

  private record SearchScan(JsonNode asset, byte[] lastBody) {}

  private record Exchange(int status, byte[] body) {}
}
