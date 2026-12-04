package com.github.klboke.kkrepo.compat;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SecurityAdminBlackBoxCompatibilityTest {
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final String NEXUS_PASSWORD_PLACEHOLDER = "#~NEXUS~PLACEHOLDER~PASSWORD~#";

  @Test
  void privilegeFormRepositoryFieldsMatchNexusStoreContracts() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    JsonNode reference = config.reference().extDirect("coreui_Privilege", "readTypes");
    JsonNode candidate = config.candidate().extDirect("coreui_Privilege", "readTypes");

    assertRepositoryField(reference, "repository-view", "coreui_Repository.readReferencesAddingEntryForAll");
    assertRepositoryField(candidate, "repository-view", "coreui_Repository.readReferencesAddingEntryForAll");
    assertRepositoryField(reference, "repository-admin", "coreui_Repository.readReferencesAddingEntryForAll");
    assertRepositoryField(candidate, "repository-admin", "coreui_Repository.readReferencesAddingEntryForAll");
    assertRepositoryField(reference, "repository-content-selector",
        "coreui_Repository.readReferencesAddingEntriesForAllFormats");
    assertRepositoryField(candidate, "repository-content-selector",
        "coreui_Repository.readReferencesAddingEntriesForAllFormats");
    assertEquals(
        "coreui_Selector.readReferences",
        field(candidate, "repository-content-selector", "contentSelector").path("storeApi").asText());
  }

  /** Nexus 3.94 UI posts expressions here before persisting a selector. */
  @Test
  void contentSelectorManagementPreviewAndWriteIsolationMatchNexus() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");
    String suffix = Long.toString(System.currentTimeMillis());
    String repo = "csel-raw-" + suffix;
    ContentSelectorFixture fixture = new ContentSelectorFixture("csel-" + suffix,
        "csel-priv-" + suffix, "csel-role-" + suffix, "csel-user-" + suffix, "NxpCompat123!");
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      try {
        // Fixture setup uses each product's existing repository management API.
        if (admin.equals(config.candidate())) {
          admin.postJson("/internal/repositories", Map.of("name", repo, "recipe", "raw-hosted", "online", true,
              "blobStoreName", "default", "strictContentTypeValidation", false,
              "hosted", Map.of("writePolicy", "ALLOW"))).assertStatus(201, "create isolated kkrepo repository");
        } else {
          admin.postJson("/service/rest/v1/repositories/raw/hosted", Map.of("name", repo, "online", true,
              "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false, "writePolicy", "ALLOW")))
              .assertStatus(201, "create isolated Nexus repository");
        }
        admin.postJson("/service/rest/v1/security/content-selectors", Map.of("name", fixture.selectorName(),
            "type", "csel", "description", "Selector contract", "expression", "format == 'raw' and path =^ '/team/'"))
            .assertStatus(204, "create selector");
        admin.postJson("/service/rest/v1/security/privileges/repository-content-selector", Map.of(
            "name", fixture.privilegeId(), "description", "Selector contract", "contentSelector", fixture.selectorName(),
            "format", "raw", "repository", repo, "actions", List.of("browse", "read", "edit")))
            .assertStatus(201, "create selector privilege");
        admin.postJson("/service/rest/v1/security/roles", Map.of("id", fixture.roleId(), "name", fixture.roleId(),
            "description", "Selector contract", "privileges", List.of(fixture.privilegeId()), "roles", List.of()))
            .assertStatus(200, "create role");
        admin.postJson("/service/rest/v1/security/users", Map.of("userId", fixture.userId(), "firstName", "Selector",
            "lastName", "Contract", "emailAddress", "selector@example.invalid", "password", fixture.password(),
            "status", "active", "roles", List.of(fixture.roleId()))).assertStatus(200, "create user");
        Endpoint user = admin.as(fixture.userId(), fixture.password());
        var allowed = user.send("PUT", "/repository/" + repo + "/team/a.txt",
            HttpRequest.BodyPublishers.ofString("allowed"), "text/plain");
        assertTrue(allowed.status() >= 200 && allowed.status() < 300, allowed.bodyText());
        user.send("PUT", "/repository/" + repo + "/private/secret.txt",
            HttpRequest.BodyPublishers.ofString("denied"), "text/plain").assertStatus(403, "nonmatching upload denied");
        user.get("/repository/" + repo + "/team/a.txt").assertStatus(200, "matching download allowed");
        var previewInput = Map.of("repository", repo, "type", "csel", "expression", "path =^ '/team/'");
        user.postJson("/service/rest/internal/ui/content-selectors/preview", previewInput)
            .assertStatus(403, "repository rights do not grant administrative preview");
        var preview = admin.postJson("/service/rest/internal/ui/content-selectors/preview", previewInput);
        preview.assertStatus(200, "preview");
        var json = MAPPER.readTree(preview.bodyText());
        assertEquals(1, json.path("total").asInt());
        assertEquals("/team/a.txt", json.path("results").get(0).path("name").asText());
        assertEquals(repo, json.path("results").get(0).path("repositoryName").asText());
        admin.send("PUT", "/service/rest/v1/security/content-selectors/" + fixture.selectorName(),
            HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of("expression", "path ==", "description", "invalid"))),
            "application/json").assertStatus(400, "invalid update rejected");
        user.get("/repository/" + repo + "/team/a.txt").assertStatus(200, "invalid update preserves grant");
        admin.delete("/service/rest/v1/security/content-selectors/" + fixture.selectorName())
            .assertStatus(400, "referenced selector cannot be deleted");
        Optional<String> secondaryUrl = setting("compat.security.secondaryBaseUrl", "SECURITY_KKREPO_SECONDARY_BASE_URL");
        if (admin.equals(config.candidate()) && secondaryUrl.isPresent()) {
          Endpoint secondary = new Endpoint(secondaryUrl.get(), fixture.userId(), fixture.password());
          awaitSelectorWrite(secondary, "/repository/" + repo + "/team/a.txt", true);
          admin.send("PUT", "/service/rest/v1/security/content-selectors/" + fixture.selectorName(),
              HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(Map.of(
                  "expression", "format == 'raw' and path =^ '/private/'", "description", "Changed on primary"))),
              "application/json").assertStatus(204, "change selector on primary");
          awaitSelectorWrite(secondary, "/repository/" + repo + "/team/a.txt", false);
          awaitSelectorWrite(secondary, "/repository/" + repo + "/private/new.txt", true);
        }
      } finally {
        admin.delete("/repository/" + repo + "/team/a.txt").assertDeleted("remove selector test asset");
        admin.delete("/repository/" + repo + "/private/new.txt").assertDeleted("remove secondary selector test asset");
        cleanupContentSelectorFixture(admin, fixture);
        admin.delete((admin.equals(config.candidate()) ? "/internal/repositories/" : "/service/rest/v1/repositories/")
            + repo).assertDeleted("remove isolated raw repository");
      }
    }
  }

  private static void awaitSelectorWrite(Endpoint endpoint, String path, boolean allowed) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
    Exchange result;
    do {
      result = endpoint.send("PUT", path, HttpRequest.BodyPublishers.ofString("replica selector fixture"), "text/plain");
      if (allowed ? result.status() >= 200 && result.status() < 300 : result.status() == 403) return;
      Thread.sleep(100);
    } while (System.nanoTime() < deadline);
    throw new AssertionError("Selector replica did not converge for " + path + ": " + result);
  }

  @Test
  void contentSelectorPreviewValidatesCselBeforeSearching() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true");
    for (String expression : List.of(
        "format == \"raw\" and path =^ \"/team/\"",
        "path =~ \"^/team/.*\"")) {
      for (Endpoint endpoint : List.of(config.reference(), config.candidate())) {
        Exchange result = endpoint.postJson("/service/rest/internal/ui/content-selectors/preview",
            Map.of("repository", "*-raw", "type", "csel", "expression", expression));
        result.assertStatus(200, "preview valid selector");
        assertTrue(MAPPER.readTree(result.bodyText()).path("results").isArray());
        assertTrue(MAPPER.readTree(result.bodyText()).path("results").size() <= 10);
      }
    }
    for (String expression : List.of("path ==", "maven.groupId == \"org.example\"",
        "not (path == \"/private/\")")) {
      for (Endpoint endpoint : List.of(config.reference(), config.candidate())) {
        endpoint.postJson("/service/rest/internal/ui/content-selectors/preview",
            Map.of("repository", "*-raw", "type", "csel", "expression", expression))
            .assertStatus(400, "reject unsupported CSEL");
      }
    }
  }

  @Test
  void repositoryReferenceStoreIncludesAllRepositorySelectors() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    JsonNode reference = config.reference()
        .extDirect("coreui_Repository", "readReferencesAddingEntriesForAllFormats", "{}");
    JsonNode candidate = config.candidate()
        .extDirect("coreui_Repository", "readReferencesAddingEntriesForAllFormats", "{}");

    assertReferenceRow(reference, "*", "(All Repositories)");
    assertReferenceRow(candidate, "*", "(All Repositories)");
    assertReferenceRow(reference, "*-maven2", "(All maven2 Repositories)");
    assertReferenceRow(candidate, "*-maven2", "(All maven2 Repositories)");
    JsonNode mavenPublic = referenceRow(candidate, "maven-public");
    assertEquals("maven2", mavenPublic.path("format").asText());
    assertEquals("group", mavenPublic.path("type").asText());
    assertEquals("MIXED", mavenPublic.path("versionPolicy").asText());
    assertTrue(mavenPublic.path("status").path("online").asBoolean());
  }

  @Test
  void realmTypesExposeSupportedNexusRealmNames() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    JsonNode reference = config.reference().extDirect("coreui_RealmSettings", "readRealmTypes");
    JsonNode candidate = config.candidate().extDirect("coreui_RealmSettings", "readRealmTypes");

    assertReferenceRow(reference, "NexusAuthenticatingRealm", "Local Authenticating Realm");
    assertReferenceRow(reference, "NexusAuthorizingRealm", "Local Authorizing Realm");
    assertReferenceRow(reference, "LdapRealm", "LDAP Realm");
    assertReferenceRow(candidate, "NexusAuthenticatingRealm", "Local Authenticating Realm");
    assertReferenceRow(candidate, "NexusAuthorizingRealm", "Local Authorizing Realm");
    assertReferenceRow(candidate, "LdapRealm", "LDAP Realm");
    assertReferenceRow(candidate, "OidcRealm", "OIDC Realm");
  }

  @Test
  void userReadContractMatchesNexusForBuiltInUsers() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    JsonNode reference = config.reference().extDirect(
        "coreui_User", "read", "{\"page\":1,\"start\":0,\"limit\":25}");
    JsonNode candidate = config.candidate().extDirect(
        "coreui_User", "read", "{\"page\":1,\"start\":0,\"limit\":25}");

    assertUserRow(reference, "admin", "default", NEXUS_PASSWORD_PLACEHOLDER, false);
    assertUserRow(reference, "anonymous", "default", NEXUS_PASSWORD_PLACEHOLDER, false);
    assertUserRow(candidate, "admin", "default", NEXUS_PASSWORD_PLACEHOLDER, false);
    assertUserRow(candidate, "anonymous", "default", NEXUS_PASSWORD_PLACEHOLDER, false);
    assertArrayContains(candidateRow(reference, "admin", "userId").path("roles"), "nx-admin");
    assertArrayContains(candidateRow(candidate, "admin", "userId").path("roles"), "nx-admin");
  }

  @Test
  void roleAndPrivilegeReadContractsIncludeCoreBuiltIns() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    JsonNode referenceRoles = config.reference().extDirect("coreui_Role", "read");
    JsonNode candidateRoles = config.candidate().extDirect("coreui_Role", "read");
    JsonNode referencePrivileges = config.reference().extDirect(
        "coreui_Privilege", "read", "{\"page\":1,\"start\":0,\"limit\":1000}");
    JsonNode candidatePrivileges = config.candidate().extDirect(
        "coreui_Privilege", "read", "{\"page\":1,\"start\":0,\"limit\":1000}");

    assertRoleRow(referenceRoles, "nx-admin", "Nexus", true);
    assertRoleRow(candidateRoles, "nx-admin", "Nexus", true);
    assertRoleRow(referenceRoles, "nx-anonymous", "Nexus", true);
    assertRoleRow(candidateRoles, "nx-anonymous", "Nexus", true);
    assertPrivilegeRow(referencePrivileges, "nx-all", "wildcard", "nexus:*");
    assertPrivilegeRow(candidatePrivileges, "nx-all", "wildcard", "nexus:*");
    assertPrivilegeRow(referencePrivileges, "nx-apikey-all", "application", "nexus:apikey:*");
    assertPrivilegeRow(candidatePrivileges, "nx-apikey-all", "application", "nexus:apikey:*");
  }

  @Test
  void anonymousNugetDenialAdvertisesBasicChallenge() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    AnonymousChallengeFixture fixture = new AnonymousChallengeFixture(
        "auth-nuget-" + suffix,
        "auth-role-" + suffix,
        "auth-user-" + suffix,
        "NxpCompat123!");
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      Map<String, Object> originalAnonymous = anonymousSettings(admin);
      try {
        installAnonymousChallengeFixture(admin, config, fixture);
        admin.putJson("/service/rest/v1/security/anonymous", Map.of(
            "enabled", true,
            "userId", fixture.userId(),
            "realmName", "NexusAuthorizingRealm"))
            .assertStatus(200, "enable restricted anonymous user");

        Exchange anonymous = admin.withoutAuthentication()
            .get("/repository/" + fixture.repository() + "/index.json");
        anonymous.assertStatus(401, "anonymous repository denial should challenge");
        assertTrue(anonymous.wwwAuthenticate().orElse("")
                .toLowerCase(Locale.ROOT).startsWith("basic "),
            "anonymous denial should advertise Basic authentication");
      } finally {
        admin.putJson("/service/rest/v1/security/anonymous", originalAnonymous)
            .assertStatus(200, "restore anonymous settings");
        admin.delete("/service/rest/v1/security/users/" + fixture.userId())
            .assertDeleted("delete anonymous challenge user");
        admin.delete("/service/rest/v1/security/roles/" + fixture.roleId())
            .assertDeleted("delete anonymous challenge role");
        admin.delete((admin.equals(config.candidate())
                ? "/internal/repositories/"
                : "/service/rest/v1/repositories/") + fixture.repository())
            .assertDeleted("delete anonymous challenge repository");
      }
    }
  }

  /**
   * Nexus authorizes credential-free writes against the anonymous user's privileges: generic PUT
   * needs edit (add alone challenges), delete is separate, and other repositories stay protected.
   */
  @Test
  void anonymousWritesFollowTheAnonymousUserPrivilegesLikeNexus() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    AnonymousWriteFixture fixture = new AnonymousWriteFixture(
        "anon-w-mvn-" + suffix,
        "anon-ro-mvn-" + suffix,
        "anon-w-raw-" + suffix,
        "anon-w-mvn-priv-" + suffix,
        "anon-w-raw-priv-" + suffix,
        "anon-w-role-" + suffix,
        "anon-w-user-" + suffix,
        "NxpCompat123!");
    String jar = "/com/acme/anon/app/1.0/app-1.0.jar";
    Map<String, List<Integer>> statuses = new java.util.LinkedHashMap<>();
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      Map<String, Object> originalAnonymous = anonymousSettings(admin);
      List<Integer> observed = new java.util.ArrayList<>();
      statuses.put(admin.equals(config.reference()) ? "nexus" : "kkrepo", observed);
      try {
        installAnonymousWriteFixture(admin, config, fixture);
        admin.putJson("/service/rest/v1/security/anonymous", Map.of(
            "enabled", true,
            "userId", fixture.userId(),
            "realmName", "NexusAuthorizingRealm"))
            .assertStatus(200, "enable anonymous write user");
        Endpoint anonymous = admin.withoutAuthentication();

        Exchange addOnly = anonymous.send("PUT", "/repository/" + fixture.writableMaven() + jar,
            HttpRequest.BodyPublishers.ofString("jar"), "application/java-archive");
        observed.add(addOnly.status());
        assertChallenge(addOnly, "anonymous Maven PUT with only add");

        updateMavenWritePrivilege(admin, fixture, List.of("browse", "read", "add", "edit"));
        Exchange deployed = anonymous.send("PUT", "/repository/" + fixture.writableMaven() + jar,
            HttpRequest.BodyPublishers.ofString("jar"), "application/java-archive");
        observed.add(deployed.status());
        assertTrue(deployed.status() >= 200 && deployed.status() < 300,
            "anonymous Maven PUT with edit: " + deployed.status() + " " + deployed.bodyText());
        anonymous.get("/repository/" + fixture.writableMaven() + jar)
            .assertStatus(200, "anonymous read back");

        Exchange protectedRepository = anonymous.send("PUT", "/repository/" + fixture.protectedMaven() + jar,
            HttpRequest.BodyPublishers.ofString("jar"), "application/java-archive");
        observed.add(protectedRepository.status());
        assertChallenge(protectedRepository, "anonymous PUT to a repository without privileges");

        Exchange deleteWithoutPrivilege = anonymous.delete("/repository/" + fixture.writableMaven() + jar);
        observed.add(deleteWithoutPrivilege.status());
        assertChallenge(deleteWithoutPrivilege, "anonymous DELETE without delete privilege");

        updateMavenWritePrivilege(admin, fixture, List.of("browse", "read", "add", "edit", "delete"));
        Exchange deleted = anonymous.delete("/repository/" + fixture.writableMaven() + jar);
        observed.add(deleted.status());
        assertTrue(deleted.status() >= 200 && deleted.status() < 300,
            "anonymous DELETE with delete privilege: " + deleted.status() + " " + deleted.bodyText());

        Exchange rawPut = anonymous.send("PUT", "/repository/" + fixture.writableRaw() + "/anon/put.txt",
            HttpRequest.BodyPublishers.ofString("put"), "text/plain");
        observed.add(rawPut.status());
        assertTrue(rawPut.status() >= 200 && rawPut.status() < 300,
            "anonymous Raw PUT: " + rawPut.status() + " " + rawPut.bodyText());

        String boundary = "kkrepo-anon-" + suffix;
        Exchange rawUpload = anonymous.send("POST",
            "/service/rest/v1/components?repository=" + fixture.writableRaw(),
            HttpRequest.BodyPublishers.ofString(rawUploadBody(boundary), StandardCharsets.UTF_8),
            "multipart/form-data; boundary=" + boundary);
        observed.add(rawUpload.status());
        assertTrue(rawUpload.status() >= 200 && rawUpload.status() < 300,
            "anonymous Raw component upload: " + rawUpload.status() + " " + rawUpload.bodyText());
        anonymous.get("/repository/" + fixture.writableRaw() + "/anon/upload.txt")
            .assertStatus(200, "anonymous read back uploaded component");

        Exchange invalidCredentials = anonymous.as("missing-" + suffix, "invalid")
            .send("PUT", "/repository/" + fixture.writableRaw() + "/anon/invalid.txt",
                HttpRequest.BodyPublishers.ofString("invalid"), "text/plain");
        observed.add(invalidCredentials.status());
        invalidCredentials.assertStatus(401, "invalid credentials never fall back to anonymous");
      } finally {
        admin.putJson("/service/rest/v1/security/anonymous", originalAnonymous)
            .assertStatus(200, "restore anonymous settings");
        cleanupAnonymousWriteFixture(admin, config, fixture, jar);
      }
    }
    assertEquals(statuses.get("nexus"), statuses.get("kkrepo"), "anonymous write status sequence");
  }

  private static void assertChallenge(Exchange exchange, String label) {
    exchange.assertStatus(401, label + " should challenge");
    assertTrue(exchange.wwwAuthenticate().orElse("").toLowerCase(Locale.ROOT).startsWith("basic "),
        label + " should advertise Basic authentication");
  }

  private static String rawUploadBody(String boundary) {
    return rawUploadBody(boundary, "/anon", List.of("upload.txt"));
  }

  private static String rawUploadBody(String boundary, String directory, List<String> filenames) {
    StringBuilder body = new StringBuilder()
        .append("--").append(boundary).append("\r\n")
        .append("Content-Disposition: form-data; name=\"raw.directory\"\r\n\r\n")
        .append(directory).append("\r\n");
    for (int i = 0; i < filenames.size(); i++) {
      String field = "raw.asset" + (i + 1);
      body.append("--").append(boundary).append("\r\n")
          .append("Content-Disposition: form-data; name=\"").append(field)
          .append("\"; filename=\"upload-").append(i + 1).append(".txt\"\r\n")
          .append("Content-Type: text/plain\r\n\r\nuploaded\r\n")
          .append("--").append(boundary).append("\r\n")
          .append("Content-Disposition: form-data; name=\"").append(field).append(".filename\"\r\n\r\n")
          .append(filenames.get(i)).append("\r\n");
    }
    return body.append("--").append(boundary).append("--\r\n").toString();
  }

  private static Exchange rawUpload(
      Endpoint endpoint, String repository, String directory, List<String> filenames) throws Exception {
    String boundary = "kkrepo-raw-" + System.nanoTime();
    return endpoint.send("POST", "/service/rest/v1/components?repository=" + repository,
        HttpRequest.BodyPublishers.ofString(rawUploadBody(boundary, directory, filenames), StandardCharsets.UTF_8),
        "multipart/form-data; boundary=" + boundary);
  }

  /**
   * Nexus authorizes each Raw component upload destination separately (RawUploadHandlerSupport):
   * a batch inside the content-selector scope succeeds, and a batch with any denied destination is
   * rejected with 400 before anything is written.
   */
  @Test
  void anonymousRawComponentUploadAuthorizesEachDestinationLikeNexus() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    String repository = "anon-raw-sel-" + suffix;
    String selector = "anon-raw-sel-" + suffix;
    String privilege = "anon-raw-sel-priv-" + suffix;
    String role = "anon-raw-sel-role-" + suffix;
    String user = "anon-raw-sel-user-" + suffix;
    List<String> written = List.of("team-a/put.txt", "team-a/ok1.txt", "team-a/ok2.txt",
        "team-a/mixed.txt", "private/mixed.txt", "private/put.txt");
    Map<String, List<Object>> observed = new java.util.LinkedHashMap<>();
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      Map<String, Object> originalAnonymous = anonymousSettings(admin);
      List<Object> results = new java.util.ArrayList<>();
      observed.put(admin.equals(config.reference()) ? "nexus" : "kkrepo", results);
      try {
        createRawHostedRepository(admin, repository, admin.equals(config.candidate()));
        admin.postJson("/service/rest/v1/security/content-selectors", Map.of("name", selector,
            "description", "Anonymous Raw upload scope", "expression", "format == 'raw' and path =^ '/team-a/'"))
            .assertStatus(204, "create content selector");
        admin.postJson("/service/rest/v1/security/privileges/repository-content-selector", Map.of(
            "name", privilege, "description", "Anonymous Raw upload scope", "contentSelector", selector,
            "format", "raw", "repository", repository, "actions", List.of("browse", "read", "edit")))
            .assertStatus(201, "create content selector privilege");
        admin.postJson("/service/rest/v1/security/roles", Map.of("id", role, "name", role,
            "description", "Anonymous Raw upload scope", "privileges", List.of(privilege), "roles", List.of()))
            .assertStatus(200, "create role");
        admin.postJson("/service/rest/v1/security/users", Map.of("userId", user, "firstName", "Anonymous",
            "lastName", "Raw", "emailAddress", user + "@example.invalid", "password", "NxpCompat123!",
            "status", "active", "roles", List.of(role))).assertStatus(200, "create user");
        admin.putJson("/service/rest/v1/security/anonymous", Map.of("enabled", true, "userId", user,
            "realmName", "NexusAuthorizingRealm")).assertStatus(200, "enable scoped anonymous user");
        Endpoint anonymous = admin.withoutAuthentication();

        Exchange putInside = anonymous.send("PUT", "/repository/" + repository + "/team-a/put.txt",
            HttpRequest.BodyPublishers.ofString("put"), "text/plain");
        results.add(putInside.status());
        Exchange putOutside = anonymous.send("PUT", "/repository/" + repository + "/private/put.txt",
            HttpRequest.BodyPublishers.ofString("put"), "text/plain");
        results.add(putOutside.status());

        Exchange inside = rawUpload(anonymous, repository, "/team-a", List.of("ok1.txt", "ok2.txt"));
        results.add(inside.status());
        assertTrue(inside.status() >= 200 && inside.status() < 300,
            "upload within the selector scope: " + inside.status() + " " + inside.bodyText());
        results.add(admin.get("/repository/" + repository + "/team-a/ok1.txt").status());
        results.add(admin.get("/repository/" + repository + "/team-a/ok2.txt").status());

        Exchange mixed = rawUpload(anonymous, repository, "/", List.of("team-a/mixed.txt", "private/mixed.txt"));
        results.add(mixed.status());
        assertTrue(mixed.bodyText().contains("Not authorized for requested path '/private/mixed.txt'"),
            "mixed batch denial message: " + mixed.bodyText());
        results.add(admin.get("/repository/" + repository + "/team-a/mixed.txt").status());
        results.add(admin.get("/repository/" + repository + "/private/mixed.txt").status());
      } finally {
        admin.putJson("/service/rest/v1/security/anonymous", originalAnonymous)
            .assertStatus(200, "restore anonymous settings");
        for (String path : written) {
          admin.delete("/repository/" + repository + "/" + path).assertDeleted("delete " + path);
        }
        admin.delete("/service/rest/v1/security/users/" + user).assertDeleted("delete user");
        admin.delete("/service/rest/v1/security/roles/" + role).assertDeleted("delete role");
        admin.delete("/service/rest/v1/security/privileges/" + privilege).assertDeleted("delete privilege");
        admin.delete("/service/rest/v1/security/content-selectors/" + selector).assertDeleted("delete selector");
        admin.delete((admin.equals(config.candidate()) ? "/internal/repositories/" : "/service/rest/v1/repositories/")
            + repository).assertDeleted("delete repository");
      }
    }
    // PUT inside 201, PUT outside 401, scoped batch 204 + both readable, mixed batch 400 + nothing written.
    assertEquals(List.of(201, 401, 204, 200, 200, 400, 404, 404), observed.get("nexus"), "Nexus reference");
    assertEquals(observed.get("nexus"), observed.get("kkrepo"), "anonymous Raw upload status sequence");
  }

  @Test
  void anonymousAssetLookupHidesPathsExcludedByTheContentSelectorLikeNexus() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String name = "anon-asset-" + System.nanoTime();
    String search = "/service/rest/v1/search/assets?repository=" + name;
    List<String> paths = List.of("team-a/visible.txt", "private/hidden.txt", "team-a/missing.txt");
    Map<String, Object> role = Map.of("id", name, "name", name, "description", name,
        "roles", List.of(), "privileges", List.of(name, "nx-search-read"));
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      boolean candidate = admin.equals(config.candidate());
      Map<String, Object> originalAnonymous = anonymousSettings(admin);
      try {
        createRawHostedRepository(admin, name, candidate);
        for (String path : paths) {
          admin.send("PUT", "/repository/" + name + "/" + path,
              HttpRequest.BodyPublishers.ofString(path), "text/plain").assertStatus(201, "publish " + path);
        }
        Map<String, String> assets = awaitAssetLookupPaths(admin, search, paths);
        String visible = assets.get("team-a/visible.txt");
        String hidden = assets.get("private/hidden.txt");
        String missing = assets.get("team-a/missing.txt");
        admin.delete(missing).assertStatus(204, "remove asset to obtain a valid missing ID");

        admin.postJson("/service/rest/v1/security/content-selectors", Map.of("name", name,
            "description", name, "expression", "format == 'raw' and path =^ '/team-a/'"))
            .assertStatus(204, "create scoped selector");
        admin.postJson("/service/rest/v1/security/privileges/repository-content-selector", Map.of(
            "name", name, "description", name, "contentSelector", name, "format", "raw",
            "repository", name, "actions", List.of("browse", "read")))
            .assertStatus(201, "create scoped privilege");
        admin.postJson("/service/rest/v1/security/roles", role).assertStatus(200, "create scoped role");
        admin.postJson("/service/rest/v1/security/users", Map.of("userId", name, "firstName", "Anonymous",
            "lastName", "Asset", "emailAddress", name + "@example.invalid", "password", "NxpCompat123!",
            "status", "active", "roles", List.of(name))).assertStatus(200, "create scoped user");
        admin.putJson("/service/rest/v1/security/anonymous", Map.of("enabled", true, "userId", name,
            "realmName", "NexusAuthorizingRealm")).assertStatus(200, "enable scoped anonymous user");

        Endpoint anonymous = admin.withoutAuthentication();
        anonymous.get(visible).assertStatus(200, "visible asset lookup");
        anonymous.delete(visible).assertStatus(403, "visible asset without a delete grant");
        for (String unreadable : List.of(hidden, missing)) {
          Exchange read = anonymous.get(unreadable);
          Exchange delete = anonymous.delete(unreadable);
          read.assertStatus(404, "hidden or missing asset lookup");
          delete.assertStatus(404, "hidden or missing asset deletion");
          assertTrue(read.wwwAuthenticate().isEmpty() && delete.wwwAuthenticate().isEmpty(),
              "a filtered or missing asset cannot trigger a credential challenge");
        }
        Exchange scopedSearch = anonymous.get(search);
        scopedSearch.assertStatus(200, "search with a scoped repository grant");
        assertTrue(!scopedSearch.bodyText().contains("private/hidden.txt"), "search must hide the excluded path");

        Exchange roleUpdate = admin.putJson("/service/rest/v1/security/roles/" + name, Map.of(
            "id", name, "name", name, "description", name, "roles", List.of(),
            "privileges", List.of("nx-search-read")));
        assertTrue(roleUpdate.status() == 200 || roleUpdate.status() == 204, roleUpdate.bodyText());
        anonymous.get(hidden).assertStatus(403, "lookup without repository access");
        anonymous.get(missing).assertStatus(403, "missing ID without repository access");
        anonymous.delete(hidden).assertStatus(403, "delete without repository access");
        Exchange noRepositorySearch = anonymous.get(search);
        noRepositorySearch.assertStatus(200, "search without repository access");
        assertTrue(MAPPER.readTree(noRepositorySearch.bodyText()).path("items").isEmpty());
        admin.get(hidden).assertStatus(200, "denied delete keeps the hidden asset");
      } finally {
        admin.putJson("/service/rest/v1/security/anonymous", originalAnonymous)
            .assertStatus(200, "restore anonymous settings");
        for (String path : paths) {
          admin.delete("/repository/" + name + "/" + path).assertDeleted("remove raw fixture " + path);
        }
        admin.delete("/service/rest/v1/security/users/" + name).assertDeleted("remove scoped user");
        admin.delete("/service/rest/v1/security/roles/" + name).assertDeleted("remove scoped role");
        admin.delete("/service/rest/v1/security/privileges/" + name).assertDeleted("remove scoped privilege");
        admin.delete("/service/rest/v1/security/content-selectors/" + name).assertDeleted("remove scoped selector");
        admin.delete((candidate ? "/internal/repositories/" : "/service/rest/v1/repositories/") + name)
            .assertDeleted("remove raw fixture repository");
      }
    }
  }

  private static Map<String, String> awaitAssetLookupPaths(Endpoint admin, String search, List<String> paths)
      throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(25).toNanos();
    while (System.nanoTime() < deadline) {
      Exchange result = admin.get(search);
      result.assertStatus(200, "find test asset IDs");
      Map<String, String> ids = new HashMap<>();
      for (JsonNode asset : MAPPER.readTree(result.bodyText()).path("items")) {
        String path = asset.path("path").asText().replaceFirst("^/", "");
        ids.put(path, "/service/rest/v1/assets/"
            + URLEncoder.encode(asset.path("id").asText(), StandardCharsets.UTF_8));
      }
      if (ids.keySet().containsAll(paths)) {
        return ids;
      }
      Thread.sleep(200);
    }
    throw new AssertionError("Assets did not become searchable: " + paths);
  }

  private static void createRawHostedRepository(Endpoint admin, String name, boolean candidate) throws Exception {
    if (candidate) {
      admin.postJson("/internal/repositories", Map.of("name", name, "recipe", "raw-hosted",
          "online", true, "blobStoreName", "default", "strictContentTypeValidation", false,
          "hosted", Map.of("writePolicy", "ALLOW"))).assertStatus(201, "create kkrepo Raw repository");
    } else {
      admin.postJson("/service/rest/v1/repositories/raw/hosted", Map.of("name", name, "online", true,
          "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
              "writePolicy", "ALLOW"))).assertStatus(201, "create Nexus Raw repository");
    }
  }

  private static void installAnonymousWriteFixture(
      Endpoint endpoint, Config config, AnonymousWriteFixture fixture) throws Exception {
    for (String repository : List.of(fixture.writableMaven(), fixture.protectedMaven())) {
      if (endpoint.equals(config.candidate())) {
        endpoint.postJson("/internal/repositories", Map.of(
            "name", repository,
            "recipe", "maven2-hosted",
            "online", true,
            "blobStoreName", "default",
            "hosted", Map.of("writePolicy", "ALLOW", "versionPolicy", "RELEASE", "layoutPolicy", "STRICT")))
            .assertStatus(201, "create kkrepo Maven repository " + repository);
      } else {
        endpoint.postJson("/service/rest/v1/repositories/maven/hosted", Map.of(
            "name", repository,
            "online", true,
            "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
                "writePolicy", "ALLOW"),
            "maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "STRICT")))
            .assertStatus(201, "create Nexus Maven repository " + repository);
      }
    }
    if (endpoint.equals(config.candidate())) {
      endpoint.postJson("/internal/repositories", Map.of(
          "name", fixture.writableRaw(),
          "recipe", "raw-hosted",
          "online", true,
          "blobStoreName", "default",
          "strictContentTypeValidation", false,
          "hosted", Map.of("writePolicy", "ALLOW")))
          .assertStatus(201, "create kkrepo Raw repository");
    } else {
      endpoint.postJson("/service/rest/v1/repositories/raw/hosted", Map.of(
          "name", fixture.writableRaw(),
          "online", true,
          "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
              "writePolicy", "ALLOW")))
          .assertStatus(201, "create Nexus Raw repository");
    }
    endpoint.postJson("/service/rest/v1/security/privileges/repository-view",
        mavenWritePrivilege(fixture, List.of("browse", "read", "add")))
        .assertStatus(201, "create anonymous Maven write privilege");
    endpoint.postJson("/service/rest/v1/security/privileges/repository-view", Map.of(
        "name", fixture.rawPrivilegeId(),
        "description", "Anonymous write compatibility",
        "format", "raw",
        "repository", fixture.writableRaw(),
        "actions", List.of("browse", "read", "edit")))
        .assertStatus(201, "create anonymous Raw write privilege");
    endpoint.postJson("/service/rest/v1/security/roles", Map.of(
        "id", fixture.roleId(),
        "name", fixture.roleId(),
        "description", "Anonymous write compatibility",
        "privileges", List.of(fixture.mavenPrivilegeId(), fixture.rawPrivilegeId(), "nx-healthcheck-read"),
        "roles", List.of()))
        .assertStatus(200, "create anonymous write role");
    endpoint.postJson("/service/rest/v1/security/users", Map.of(
        "userId", fixture.userId(),
        "firstName", "Anonymous",
        "lastName", "Writer",
        "emailAddress", fixture.userId() + "@example.invalid",
        "password", fixture.password(),
        "status", "active",
        "roles", List.of(fixture.roleId())))
        .assertStatus(200, "create anonymous write user");
  }

  private static Map<String, Object> mavenWritePrivilege(AnonymousWriteFixture fixture, List<String> actions) {
    return Map.of(
        "name", fixture.mavenPrivilegeId(),
        "description", "Anonymous write compatibility",
        "format", "maven2",
        "repository", fixture.writableMaven(),
        "actions", actions);
  }

  private static void updateMavenWritePrivilege(
      Endpoint endpoint, AnonymousWriteFixture fixture, List<String> actions) throws Exception {
    endpoint.putJson("/service/rest/v1/security/privileges/repository-view/" + fixture.mavenPrivilegeId(),
        mavenWritePrivilege(fixture, actions))
        .assertStatus(204, "update anonymous Maven write privilege");
  }

  private static void cleanupAnonymousWriteFixture(
      Endpoint endpoint, Config config, AnonymousWriteFixture fixture, String jar) throws Exception {
    // kkrepo refuses to delete repositories that still hold components.
    endpoint.delete("/repository/" + fixture.writableMaven() + jar).assertDeleted("delete anonymous Maven asset");
    for (String path : List.of("/anon/put.txt", "/anon/upload.txt")) {
      endpoint.delete("/repository/" + fixture.writableRaw() + path).assertDeleted("delete anonymous Raw asset");
    }
    endpoint.delete("/service/rest/v1/security/users/" + fixture.userId())
        .assertDeleted("delete anonymous write user");
    endpoint.delete("/service/rest/v1/security/roles/" + fixture.roleId())
        .assertDeleted("delete anonymous write role");
    endpoint.delete("/service/rest/v1/security/privileges/" + fixture.mavenPrivilegeId())
        .assertDeleted("delete anonymous Maven write privilege");
    endpoint.delete("/service/rest/v1/security/privileges/" + fixture.rawPrivilegeId())
        .assertDeleted("delete anonymous Raw write privilege");
    String repositories = endpoint.equals(config.candidate())
        ? "/internal/repositories/"
        : "/service/rest/v1/repositories/";
    for (String repository : List.of(fixture.writableMaven(), fixture.protectedMaven(), fixture.writableRaw())) {
      endpoint.delete(repositories + repository).assertDeleted("delete anonymous write repository " + repository);
    }
  }

  /**
   * Nexus authorizes Maven Components API uploads on each uploaded asset's coordinate path
   * (MavenUploadHandlerSupport.doValidation), so a path-scoped content selector permits an
   * in-scope upload and rejects an out-of-scope one before anything is written.
   */
  @Test
  void anonymousMavenComponentUploadAuthorizesCoordinatePathsLikeNexus() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    String repository = "anon-mvn-sel-" + suffix;
    String selector = "anon-mvn-sel-" + suffix;
    String privilege = "anon-mvn-sel-priv-" + suffix;
    String role = "anon-mvn-sel-role-" + suffix;
    String user = "anon-mvn-sel-user-" + suffix;
    String permittedJar = "org/example/permitted/1.0/permitted-1.0.jar";
    Map<String, List<Object>> observed = new java.util.LinkedHashMap<>();
    for (Endpoint admin : List.of(config.reference(), config.candidate())) {
      Map<String, Object> originalAnonymous = anonymousSettings(admin);
      List<Object> results = new java.util.ArrayList<>();
      observed.put(admin.equals(config.reference()) ? "nexus" : "kkrepo", results);
      try {
        if (admin.equals(config.candidate())) {
          admin.postJson("/internal/repositories", Map.of("name", repository, "recipe", "maven2-hosted",
              "online", true, "blobStoreName", "default",
              "hosted", Map.of("writePolicy", "ALLOW", "versionPolicy", "RELEASE", "layoutPolicy", "STRICT")))
              .assertStatus(201, "create kkrepo Maven repository");
        } else {
          admin.postJson("/service/rest/v1/repositories/maven/hosted", Map.of("name", repository, "online", true,
              "storage", Map.of("blobStoreName", "default", "strictContentTypeValidation", false,
                  "writePolicy", "ALLOW"),
              "maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "STRICT")))
              .assertStatus(201, "create Nexus Maven repository");
        }
        admin.postJson("/service/rest/v1/security/content-selectors", Map.of("name", selector,
            "description", "Anonymous Maven upload scope", "expression", "format == 'maven2' and path =^ '/org/example/'"))
            .assertStatus(204, "create content selector");
        admin.postJson("/service/rest/v1/security/privileges/repository-content-selector", Map.of(
            "name", privilege, "description", "Anonymous Maven upload scope", "contentSelector", selector,
            "format", "maven2", "repository", repository, "actions", List.of("browse", "read", "edit")))
            .assertStatus(201, "create content selector privilege");
        admin.postJson("/service/rest/v1/security/roles", Map.of("id", role, "name", role,
            "description", "Anonymous Maven upload scope", "privileges", List.of(privilege), "roles", List.of()))
            .assertStatus(200, "create role");
        admin.postJson("/service/rest/v1/security/users", Map.of("userId", user, "firstName", "Anonymous",
            "lastName", "Maven", "emailAddress", user + "@example.invalid", "password", "NxpCompat123!",
            "status", "active", "roles", List.of(role))).assertStatus(200, "create user");
        admin.putJson("/service/rest/v1/security/anonymous", Map.of("enabled", true, "userId", user,
            "realmName", "NexusAuthorizingRealm")).assertStatus(200, "enable scoped anonymous user");
        Endpoint anonymous = admin.withoutAuthentication();

        Exchange put = anonymous.send("PUT", "/repository/" + repository + "/org/example/put/1.0/put-1.0.jar",
            HttpRequest.BodyPublishers.ofString("put-jar"), "application/java-archive");
        results.add(put.status());

        Exchange permitted = mavenUpload(anonymous, repository, "org.example", "permitted", "permitted-jar");
        results.add(permitted.status());
        assertTrue(permitted.status() >= 200 && permitted.status() < 300,
            "in-scope Maven component upload: " + permitted.status() + " " + permitted.bodyText());
        Exchange readBack = admin.get("/repository/" + repository + "/" + permittedJar);
        results.add(readBack.status());
        assertEquals("permitted-jar", readBack.bodyText(), "uploaded JAR content");

        Exchange denied = mavenUpload(anonymous, repository, "org.other", "denied", "denied-jar");
        results.add(denied.status());
        assertTrue(denied.bodyText().contains(
                "Not authorized for requested path '/org/other/denied/1.0/denied-1.0.jar'"),
            "out-of-scope denial message: " + denied.bodyText());
        results.add(admin.get("/repository/" + repository + "/org/other/denied/1.0/denied-1.0.jar").status());
      } finally {
        admin.putJson("/service/rest/v1/security/anonymous", originalAnonymous)
            .assertStatus(200, "restore anonymous settings");
        if (admin.equals(config.candidate())) {
          emptyKkRepoDirectory(admin, repository, "org");
        }
        admin.delete("/service/rest/v1/security/users/" + user).assertDeleted("delete user");
        admin.delete("/service/rest/v1/security/roles/" + role).assertDeleted("delete role");
        admin.delete("/service/rest/v1/security/privileges/" + privilege).assertDeleted("delete privilege");
        admin.delete("/service/rest/v1/security/content-selectors/" + selector).assertDeleted("delete selector");
        admin.delete((admin.equals(config.candidate()) ? "/internal/repositories/" : "/service/rest/v1/repositories/")
            + repository).assertDeleted("delete repository");
      }
    }
    // PUT inside 201, in-scope component upload 204 + JAR readable, out-of-scope upload 400 + not written.
    assertEquals(List.of(201, 204, 200, 400, 404), observed.get("nexus"), "Nexus reference");
    assertEquals(observed.get("nexus"), observed.get("kkrepo"), "anonymous Maven upload status sequence");
  }

  private static Exchange mavenUpload(
      Endpoint endpoint, String repository, String groupId, String artifactId, String jar) throws Exception {
    String boundary = "kkrepo-maven-" + System.nanoTime();
    StringBuilder body = new StringBuilder();
    for (var field : List.of(
        Map.entry("maven2.groupId", groupId),
        Map.entry("maven2.artifactId", artifactId),
        Map.entry("maven2.version", "1.0"),
        Map.entry("maven2.generate-pom", "true"),
        Map.entry("maven2.packaging", "jar"),
        Map.entry("maven2.asset1.extension", "jar"))) {
      body.append("--").append(boundary).append("\r\n")
          .append("Content-Disposition: form-data; name=\"").append(field.getKey()).append("\"\r\n\r\n")
          .append(field.getValue()).append("\r\n");
    }
    body.append("--").append(boundary).append("\r\n")
        .append("Content-Disposition: form-data; name=\"maven2.asset1\"; filename=\"")
        .append(artifactId).append("-1.0.jar\"\r\n")
        .append("Content-Type: application/java-archive\r\n\r\n").append(jar).append("\r\n")
        .append("--").append(boundary).append("--\r\n");
    return endpoint.send("POST", "/service/rest/v1/components?repository=" + repository,
        HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8),
        "multipart/form-data; boundary=" + boundary);
  }

  /** kkrepo refuses to delete a repository that still has components. */
  private static void emptyKkRepoDirectory(Endpoint admin, String repository, String directory) throws Exception {
    Exchange preview = admin.get("/internal/browse/" + repository + "/directory-deletion?path=" + directory);
    if (preview.status() != 200) {
      return;
    }
    String token = MAPPER.readTree(preview.bodyText()).path("selectionToken").asText();
    admin.postJson("/internal/browse/" + repository + "/directory-deletion",
        Map.of("path", directory, "confirmationPath", directory, "selectionToken", token))
        .assertStatus(200, "empty kkrepo directory " + directory);
  }

  @Test
  void nonAdminRepositoryRoleCanBrowseButCannotUseSecurityAdministration() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    NonAdminFixture fixture = new NonAdminFixture(
        "nxp-compat-read-" + suffix,
        "nxp-compat-role-" + suffix,
        "nxp-compat-user-" + suffix,
        "NxpCompat123!");

    try {
      installNonAdminFixture(config.reference(), fixture);
      installNonAdminFixture(config.candidate(), fixture);

      Endpoint referenceUser = config.reference().as(fixture.userId(), fixture.password());
      Endpoint candidateUser = config.candidate().as(fixture.userId(), fixture.password());

      assertSameStatus("non-admin maven-public repository root",
          referenceUser.get("/repository/maven-public/"),
          candidateUser.get("/repository/maven-public/"));
      assertSameStatus("non-admin maven-public browse root",
          referenceUser.get("/service/rest/repository/browse/maven-public/"),
          candidateUser.get("/service/rest/repository/browse/maven-public/"));

      Exchange referenceUsers = referenceUser.get("/service/rest/v1/security/users");
      Exchange candidateUsers = candidateUser.get("/service/rest/v1/security/users");
      assertSameStatus("non-admin security users denied", referenceUsers, candidateUsers);
      assertEquals(403, candidateUsers.status(), "kkrepo should deny non-admin security user listing");

      Exchange uploadable = candidateUser.get("/internal/repositories/uploadable");
      assertEquals(200, uploadable.status(), "kkrepo uploadable repository list status");
      assertEquals("[]", uploadable.bodyText().trim(),
          "repository upload dropdown data should be empty without nexus:component:create");
    } finally {
      cleanupNonAdminFixture(config.candidate(), fixture);
      cleanupNonAdminFixture(config.reference(), fixture);
    }
  }

  @Test
  void nonAdminContentSelectorRoleAllowsMatchingPathAndAccountsForDefaultReadGrant() throws Exception {
    Config config = Config.load();
    assumeTrue(config.enabled(), "Set COMPAT_SECURITY_ENABLED=true to run security admin compatibility checks");

    String suffix = Long.toString(System.currentTimeMillis());
    ContentSelectorFixture fixture = new ContentSelectorFixture(
        "nxp-compat-selector-" + suffix,
        "nxp-compat-csel-read-" + suffix,
        "nxp-compat-csel-role-" + suffix,
        "nxp-compat-csel-user-" + suffix,
        "NxpCompat123!");

    try {
      installContentSelectorFixture(config.reference(), fixture);
      installContentSelectorFixture(config.candidate(), fixture);

      Endpoint referenceUser = config.reference().as(fixture.userId(), fixture.password());
      Endpoint candidateUser = config.candidate().as(fixture.userId(), fixture.password());

      Exchange referenceAllowed = referenceUser.get(
          "/repository/maven-public/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.pom");
      Exchange candidateAllowed = candidateUser.get(
          "/repository/maven-public/org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.pom");
      assertSameStatus("content-selector allowed Maven path", referenceAllowed, candidateAllowed);
      assertEquals(200, candidateAllowed.status(), "content selector should allow the matching Maven path");

      Exchange referenceDenied = referenceUser.get(
          "/repository/maven-public/org/hamcrest/hamcrest-library/1.3/hamcrest-library-1.3.pom");
      Exchange candidateDenied = candidateUser.get(
          "/repository/maven-public/org/hamcrest/hamcrest-library/1.3/hamcrest-library-1.3.pom");
      if (referenceDenied.status() != candidateDenied.status()) {
        assertEquals(403, referenceDenied.status(), "Nexus without Default Role realm denies the non-matching path");
        assertEquals(200, candidateDenied.status(), "kkrepo default authenticated role grants repository read");
        assertEffectivePermission(candidateUser, "nexus:repository-view:*:*:read");
        assertEffectivePermission(candidateUser,
            "nexus:repository-content-selector:" + fixture.selectorName() + ":maven2:maven-public:read");
      } else {
        assertSameStatus("content-selector denied Maven path", referenceDenied, candidateDenied);
      }
    } finally {
      cleanupContentSelectorFixture(config.candidate(), fixture);
      cleanupContentSelectorFixture(config.reference(), fixture);
    }
  }

  private static void assertRepositoryField(JsonNode response, String privilegeType, String storeApi) {
    JsonNode repository = field(response, privilegeType, "repository");
    assertEquals("combobox", repository.path("type").asText());
    assertEquals(storeApi, repository.path("storeApi").asText());
    assertTrue(repository.path("allowAutocomplete").asBoolean());
  }

  private static void assertUserRow(
      JsonNode response,
      String userId,
      String realm,
      String password,
      boolean external) {
    JsonNode row = candidateRow(response, userId, "userId");
    assertEquals(realm, row.path("realm").asText());
    assertEquals(password, row.path("password").asText());
    assertEquals(external, row.path("external").asBoolean());
  }

  private static void assertRoleRow(JsonNode response, String roleId, String source, boolean readOnly) {
    JsonNode row = candidateRow(response, roleId, "id");
    assertEquals(source, row.path("source").asText());
    assertEquals(readOnly, row.path("readOnly").asBoolean());
  }

  private static void assertPrivilegeRow(JsonNode response, String privilegeId, String type, String permission) {
    JsonNode row = candidateRow(response, privilegeId, "id");
    assertEquals(type, row.path("type").asText());
    assertEquals(permission, row.path("permission").asText());
  }

  private static JsonNode field(JsonNode response, String privilegeType, String fieldId) {
    JsonNode type = referenceRow(response, privilegeType);
    for (JsonNode field : type.path("formFields")) {
      if (fieldId.equals(field.path("id").asText())) {
        return field;
      }
    }
    throw new AssertionError("Missing field " + fieldId + " for privilege type " + privilegeType);
  }

  private static void assertReferenceRow(JsonNode response, String id, String name) {
    JsonNode row = referenceRow(response, id);
    assertEquals(name, row.path("name").asText());
  }

  private static void assertArrayContains(JsonNode values, String expected) {
    for (JsonNode value : values) {
      if (expected.equals(value.asText())) {
        return;
      }
    }
    throw new AssertionError("Missing array value " + expected);
  }

  private static void assertEffectivePermission(Endpoint endpoint, String expected) throws Exception {
    Exchange exchange = endpoint.get("/service/rest/internal/ui/security/permissions");
    exchange.assertStatus(200, "read effective permissions");
    JsonNode permissions = MAPPER.readTree(exchange.bodyText());
    assertTrue(permissions.isArray(), "effective permissions should be an array");
    for (JsonNode permission : permissions) {
      if (expected.equals(permission.path("id").asText())) {
        assertTrue(permission.path("permitted").asBoolean(), "permission should be permitted: " + expected);
        return;
      }
    }
    throw new AssertionError("Missing effective permission " + expected);
  }

  private static JsonNode referenceRow(JsonNode response, String id) {
    return candidateRow(response, id, "id");
  }

  private static JsonNode candidateRow(JsonNode response, String id, String idField) {
    for (JsonNode row : data(response)) {
      if (id.equals(row.path(idField).asText())) {
        return row;
      }
    }
    throw new AssertionError("Missing reference row " + id);
  }

  private static Iterable<JsonNode> data(JsonNode response) {
    JsonNode data = response.path("result").path("data");
    assertTrue(data.isArray(), "ExtDirect result.data should be an array");
    return data::elements;
  }

  private static void installNonAdminFixture(Endpoint endpoint, NonAdminFixture fixture) throws Exception {
    endpoint.postJson("/service/rest/v1/security/privileges/repository-view", Map.of(
        "name", fixture.privilegeId(),
        "description", "kkrepo compatibility repository read fixture",
        "format", "maven2",
        "repository", "maven-public",
        "actions", List.of("browse", "read"))).assertStatus(201, "create repository read privilege");
    endpoint.postJson("/service/rest/v1/security/roles", Map.of(
        "id", fixture.roleId(),
        "name", fixture.roleId(),
        "description", "kkrepo compatibility non-admin role",
        "privileges", List.of(fixture.privilegeId()),
        "roles", List.of())).assertStatus(200, "create non-admin role");
    endpoint.postJson("/service/rest/v1/security/users", Map.of(
        "userId", fixture.userId(),
        "firstName", "KkRepo",
        "lastName", "Compatibility",
        "emailAddress", fixture.userId() + "@example.invalid",
        "password", fixture.password(),
        "status", "active",
        "roles", List.of(fixture.roleId()))).assertStatus(200, "create non-admin user");
  }

  private static Map<String, Object> anonymousSettings(Endpoint endpoint) throws Exception {
    Exchange response = endpoint.get("/service/rest/v1/security/anonymous");
    response.assertStatus(200, "read anonymous settings");
    JsonNode settings = MAPPER.readTree(response.bodyText());
    return Map.of(
        "enabled", settings.path("enabled").asBoolean(),
        "userId", settings.path("userId").asText(),
        "realmName", settings.path("realmName").asText());
  }

  private static void installAnonymousChallengeFixture(
      Endpoint endpoint, Config config, AnonymousChallengeFixture fixture) throws Exception {
    if (endpoint.equals(config.candidate())) {
      endpoint.postJson("/internal/repositories", Map.of(
          "name", fixture.repository(),
          "recipe", "nuget-hosted",
          "online", true,
          "blobStoreName", "default",
          "strictContentTypeValidation", true,
          "hosted", Map.of("writePolicy", "ALLOW")))
          .assertStatus(201, "create anonymous challenge kkrepo repository");
    } else {
      endpoint.postJson("/service/rest/v1/repositories/nuget/hosted", Map.of(
          "name", fixture.repository(),
          "online", true,
          "storage", Map.of(
              "blobStoreName", "default",
              "strictContentTypeValidation", true,
              "writePolicy", "ALLOW")))
          .assertStatus(201, "create anonymous challenge Nexus repository");
    }
    endpoint.postJson("/service/rest/v1/security/roles", Map.of(
        "id", fixture.roleId(),
        "name", fixture.roleId(),
        "description", "Anonymous authentication challenge compatibility",
        "privileges", List.of("nx-healthcheck-read"),
        "roles", List.of()))
        .assertStatus(200, "create anonymous challenge role");
    endpoint.postJson("/service/rest/v1/security/users", Map.of(
        "userId", fixture.userId(),
        "firstName", "Anonymous",
        "lastName", "Challenge",
        "emailAddress", fixture.userId() + "@example.invalid",
        "password", fixture.password(),
        "status", "active",
        "roles", List.of(fixture.roleId())))
        .assertStatus(200, "create anonymous challenge user");
  }

  private static void cleanupNonAdminFixture(Endpoint endpoint, NonAdminFixture fixture) throws Exception {
    endpoint.delete("/service/rest/v1/security/users/" + fixture.userId()).assertDeleted("delete non-admin user");
    endpoint.delete("/service/rest/v1/security/roles/" + fixture.roleId()).assertDeleted("delete non-admin role");
    endpoint.delete("/service/rest/v1/security/privileges/" + fixture.privilegeId())
        .assertDeleted("delete repository read privilege");
  }

  private static void installContentSelectorFixture(Endpoint endpoint, ContentSelectorFixture fixture) throws Exception {
    endpoint.postJson("/service/rest/v1/security/content-selectors", Map.of(
        "name", fixture.selectorName(),
        "type", "csel",
        "description", "kkrepo compatibility content selector fixture",
        "expression", "path =~ \"^/org/hamcrest/hamcrest-core/.*\"")).assertStatus(204, "create content selector");
    endpoint.postJson("/service/rest/v1/security/privileges/repository-content-selector", Map.of(
        "name", fixture.privilegeId(),
        "description", "kkrepo compatibility content selector read fixture",
        "contentSelector", fixture.selectorName(),
        "format", "maven2",
        "repository", "maven-public",
        "actions", List.of("read"))).assertStatus(201, "create content selector read privilege");
    endpoint.postJson("/service/rest/v1/security/roles", Map.of(
        "id", fixture.roleId(),
        "name", fixture.roleId(),
        "description", "kkrepo compatibility content selector role",
        "privileges", List.of(fixture.privilegeId()),
        "roles", List.of())).assertStatus(200, "create content selector role");
    endpoint.postJson("/service/rest/v1/security/users", Map.of(
        "userId", fixture.userId(),
        "firstName", "KkRepo",
        "lastName", "ContentSelector",
        "emailAddress", fixture.userId() + "@example.invalid",
        "password", fixture.password(),
        "status", "active",
        "roles", List.of(fixture.roleId()))).assertStatus(200, "create content selector user");
  }

  private static void cleanupContentSelectorFixture(Endpoint endpoint, ContentSelectorFixture fixture) throws Exception {
    endpoint.delete("/service/rest/v1/security/users/" + fixture.userId()).assertDeleted("delete content selector user");
    endpoint.delete("/service/rest/v1/security/roles/" + fixture.roleId()).assertDeleted("delete content selector role");
    endpoint.delete("/service/rest/v1/security/privileges/" + fixture.privilegeId())
        .assertDeleted("delete content selector read privilege");
    endpoint.delete("/service/rest/v1/security/content-selectors/" + fixture.selectorName())
        .assertDeleted("delete content selector");
  }

  private static void assertSameStatus(String label, Exchange reference, Exchange candidate) {
    assertEquals(reference.status(), candidate.status(), label + " status");
  }

  private record Config(
      boolean enabled,
      Endpoint reference,
      Endpoint candidate) {

    static Config load() {
      boolean enabled = Boolean.parseBoolean(setting("compat.security.enabled", "COMPAT_SECURITY_ENABLED")
          .orElse("false"));
      Endpoint reference = new Endpoint(
          CompatDefaults.nexusBaseUrl().orElseThrow(),
          CompatDefaults.nexusUsername().orElseThrow(),
          CompatDefaults.nexusPassword().orElseThrow());
      Endpoint candidate = new Endpoint(
          CompatDefaults.nexusPlusBaseUrl().orElseThrow(),
          CompatDefaults.nexusPlusUsername().orElseThrow(),
          CompatDefaults.nexusPlusPassword().orElseThrow());
      return new Config(enabled, reference, candidate);
    }
  }

  private record Endpoint(
      String baseUrl,
      String username,
      String password) {
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    Endpoint as(String username, String password) {
      return new Endpoint(baseUrl, username, password);
    }

    Endpoint withoutAuthentication() {
      return new Endpoint(baseUrl, null, null);
    }

    JsonNode extDirect(String action, String method, String... data) throws Exception {
      String payload = "[{\"action\":\"" + action + "\",\"method\":\"" + method
          + "\",\"type\":\"rpc\",\"tid\":1,\"data\":[" + String.join(",", data) + "]}]";
      HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl + "/service/extdirect"))
          .timeout(TIMEOUT)
          .header("Authorization", basic(username, password))
          .header("Content-Type", "application/json")
          .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
          .build();
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      assertEquals(200, response.statusCode(), baseUrl + " ExtDirect HTTP status");
      JsonNode root = MAPPER.readTree(response.body());
      JsonNode call = root.isArray() ? root.path(0) : root;
      assertNotNull(call.path("result"), baseUrl + " ExtDirect result");
      assertTrue(call.path("result").path("success").asBoolean(), baseUrl + " ExtDirect success: " + response.body());
      return call;
    }

    Exchange get(String path) throws Exception {
      return send("GET", path, HttpRequest.BodyPublishers.noBody(), null);
    }

    Exchange delete(String path) throws Exception {
      return send("DELETE", path, HttpRequest.BodyPublishers.noBody(), null);
    }

    Exchange postJson(String path, Object body) throws Exception {
      return send("POST", path, HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8),
          "application/json");
    }

    Exchange putJson(String path, Object body) throws Exception {
      return send("PUT", path,
          HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body), StandardCharsets.UTF_8),
          "application/json");
    }

    private Exchange send(
        String method,
        String path,
        HttpRequest.BodyPublisher body,
        String contentType) throws Exception {
      HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path))
          .timeout(TIMEOUT)
          .header("Accept", "*/*");
      if (username != null && password != null) {
        builder.header("Authorization", basic(username, password));
      }
      if (contentType != null) {
        builder.header("Content-Type", contentType);
      }
      HttpRequest request = builder.method(method, body).build();
      HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
      return new Exchange(
          response.statusCode(),
          response.body(),
          response.headers().firstValue("WWW-Authenticate"));
    }

    private static String basic(String username, String password) {
      String token = Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
      return "Basic " + token;
    }
  }

  private record Exchange(int status, String bodyText, Optional<String> wwwAuthenticate) {
    void assertStatus(int expected, String label) {
      assertEquals(expected, status, label + ": " + bodyText);
    }

    void assertDeleted(String label) {
      assertTrue(status == 204 || status == 404, label + " status: " + status + " body: " + bodyText);
    }
  }

  private record NonAdminFixture(String privilegeId, String roleId, String userId, String password) {
  }

  private record AnonymousChallengeFixture(
      String repository,
      String roleId,
      String userId,
      String password) {
  }

  private record AnonymousWriteFixture(
      String writableMaven,
      String protectedMaven,
      String writableRaw,
      String mavenPrivilegeId,
      String rawPrivilegeId,
      String roleId,
      String userId,
      String password) {
  }

  private record ContentSelectorFixture(
      String selectorName,
      String privilegeId,
      String roleId,
      String userId,
      String password) {
  }

  private static Optional<String> setting(String property, String env) {
    String propertyValue = System.getProperty(property);
    if (propertyValue != null && !propertyValue.isBlank()) {
      return Optional.of(propertyValue.trim());
    }
    String envValue = System.getenv(env);
    return envValue == null || envValue.isBlank() ? Optional.empty() : Optional.of(envValue.trim());
  }

  private static String stripTrailingSlash(String value) {
    String result = value == null ? "" : value.trim();
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }
}
