package com.github.klboke.kkrepo.migration.nexus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.NexusInventory;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.HttpTextResponse;
import com.github.klboke.kkrepo.migration.nexus.NexusRestClient.SourceProbe;
import com.github.klboke.kkrepo.migration.nexus.security.NexusSecurityExportReader;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import org.junit.jupiter.api.Test;

class NexusRestClientTest {
  private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

  @Test
  void readsRoutingPoliciesAndDoesNotTreatAnUnavailableApiAsAnEmptyInventory() throws Exception {
    FakeNexus nexus = new FakeNexus(true);
    nexus.routingRules = List.of(Map.of("name", "internal", "description", "", "mode", "BLOCK", "matchers", List.of("/private/.*")));
    assertEquals(nexus.routingRules, client(nexus).readInventory().routingRules());
    nexus.routingStatus = 403;
    assertTrue(client(nexus).readInventory().routingRulesError().contains("403"));
    nexus.routingStatus = 404;
    assertTrue(client(nexus).readInventory().routingRulesError().contains("404"));
  }

  @Test
  void reportsWarningWhenSourceScriptApiDoesNotExposePasswordHashes() throws Exception {
    FakeNexus nexus = new FakeNexus(false);
    NexusInventory inventory = client(nexus).readInventory();

    assertEquals(1, inventory.securityExport().users().size());
    assertFalse(inventory.securityExport().users().get(0).containsKey("passwordHash"));
    assertEquals(2, inventory.warnings().size());
    assertTrue(inventory.warnings().stream().allMatch(value -> value.contains("HTTP 410")));
  }

  @Test
  void mergesLocalUserPasswordHashesReturnedBySourceScriptApi() throws Exception {
    FakeNexus nexus = new FakeNexus(true);
    NexusInventory inventory = client(nexus).readInventory();

    assertEquals("$shiro1$SHA-512$hash", inventory.securityExport().users().get(0).get("passwordHash"));
    assertEquals(1, inventory.securityExport().apiKeys().size());
    assertEquals("NpmToken", inventory.securityExport().apiKeys().get(0).get("domain"));
    assertEquals("alice-token", inventory.securityExport().apiKeys().get(0).get("api_key"));
    assertEquals(Map.of("count", 3, "users", List.of("carol", "dave")), inventory.securityExport().legacyUserTokens());
    assertEquals(1, inventory.securityExport().roles().size());
    assertEquals("nx-admin", inventory.securityExport().roles().get(0).get("id"));
    assertEquals(List.of(), inventory.securityExport().realmOrder());
    assertEquals(false, inventory.securityExport().anonymous().get("enabled"));
    assertEquals(List.of(), inventory.warnings());
    assertEquals("3.77.2-02", inventory.probe().nexusVersion());
    assertEquals("DATASTORE_H2", inventory.probe().metadataEngine());
    assertEquals("H2 2.3.232", inventory.probe().jdbcProduct());
    assertTrue(nexus.scriptDeleted);
    assertEquals("/service/rest/v1/security/users?source=default", nexus.usersPath);
    assertEquals("/service/rest/v1/security/roles?source=default", nexus.rolesPath);
  }

  @Test
  void readsPrivilegesWithNullValuesReturnedBySourceRestApi() throws Exception {
    FakeNexus nexus = new FakeNexus(true);
    nexus.nullValuedPrivilege = true;

    NexusInventory inventory = client(nexus).readInventory();
    Map<String, Object> privilege = inventory.securityExport().privileges().getFirst();

    assertEquals("nx-pro-example", privilege.get("name"));
    assertTrue(privilege.containsKey("description"));
    assertNull(privilege.get("description"));
    assertNull(new NexusSecurityExportReader()
        .read(inventory.securityExport())
        .privileges()
        .getFirst()
        .description());
  }

  @Test
  void sourceProfileProbeRunsScriptWithTextPlainBody() throws Exception {
    FakeNexus nexus = new FakeNexus(true);
    NexusInventory inventory = client(nexus).readInventory();
    SourceProbe probe = inventory.probe();

    assertEquals("ok", probe.scriptApiStatus());
    assertTrue(probe.scriptApiCreatable());
    assertTrue(probe.scriptApiRunnable());
    assertTrue(probe.scriptApiDeleted());
    assertTrue(nexus.profileRunContentType.contains("text/plain"));
  }

  @Test
  void sourceProfileProbeIgnoresEmptyRestStatusBody() throws Exception {
    FakeNexus nexus = new FakeNexus(true);
    nexus.emptyStatusBody = true;

    NexusInventory inventory = client(nexus).readInventory();

    assertEquals("3.77.2-02", inventory.probe().nexusVersion());
    assertFalse(inventory.warnings().stream()
        .anyMatch(value -> value.contains("No content to map")));
  }

  @Test
  void includesApiPathWhenSourceRequestTimesOut() {
    NexusRestClient client = new NexusRestClient(
        "http://source.example/",
        "admin",
        "secret",
        OBJECT_MAPPER,
        false,
        request -> {
          throw new HttpTimeoutException("request timed out");
        });

    IOException thrown = assertThrows(IOException.class, client::readInventory);

    assertEquals("Nexus API /service/rest/v1/repositories timed out after 30s", thrown.getMessage());
    assertTrue(thrown.getCause() instanceof HttpTimeoutException);
  }

  @Test
  void resolvesDockerDefaultGatewayForLocalSourceUrl() {
    String routeTable = """
        Iface Destination Gateway Flags RefCnt Use Metric Mask MTU Window IRTT
        eth0 00000000 01D7A8C0 0003 0 0 0 00000000 0 0 0
        """;

    assertEquals("192.168.215.1", NexusRestClient.dockerDefaultGatewayHost(routeTable));
    assertEquals(
        URI.create("http://192.168.215.1:28090/"),
        NexusRestClient.dockerGatewayBaseUri(URI.create("http://localhost:28090/"), routeTable));
  }

  @Test
  void sourceSecurityScriptUsesClassLookupForNamedComponents() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("LOCAL_SECURITY_EXPORT_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);

    assertTrue(script.contains("container.lookup('org.sonatype.nexus.security.config.SecurityConfigurationManager')"));
    assertTrue(script.contains("new JsonSlurper().parseText(args)"));
    assertTrue(script.contains("metadataEngine == 'ORIENTDB'"));
    assertTrue(script.contains("metadataEngine.startsWith('DATASTORE')"));
    assertTrue(script.contains("container.lookup('org.sonatype.nexus.security.authc.apikey.ApiKeyLowLevelService')"));
    assertTrue(script.contains("'PubToken'"));
    // Nexus Pro user tokens are exported with their owner's realm, to be reported (never imported).
    assertTrue(script.contains("'User-Token-Realm'"));
    // ...and without their secret: both exporters drop the raw value for that domain.
    assertTrue(script.contains("'User-Token-Realm'.equalsIgnoreCase(String.valueOf(domain))"));
    assertTrue(script.contains("'User-Token-Realm'.equalsIgnoreCase(String.valueOf(document.field('domain')))"));
    assertTrue(script.contains("realmNames: realmNames"));
    assertTrue(script.contains("equalsIgnoreCase('user_token')"));
    assertTrue(script.contains("legacyUserTokens = [status: 'unreadable', table: table]"));
    assertTrue(script.contains("select distinct domain from api_key_v2 order by domain"));
    assertTrue(script.contains("loadClass('org.sonatype.nexus.orient.DatabaseInstance')"));
    assertTrue(script.contains("loadClass('org.sonatype.nexus.orient.DatabaseInstanceNames')"));
    assertTrue(script.contains("container.lookup(databaseClass, securityName)"));
    assertTrue(script.contains("container.lookup(databaseClass, 'security')"));
    assertTrue(script.contains("loadClass('com.orientechnologies.orient.core.sql.query.OSQLSynchQuery')"));
    assertTrue(script.contains("SecurityConfigurationManager unavailable"));
    assertTrue(script.contains("jdkClass('java.lang.ClassLoader')"));
    assertTrue(script.contains("jdkClass('java.io.InputStream')"));
    assertTrue(script.contains("jdkClass('java.io.ByteArrayInputStream')"));
    assertFalse(script.contains("import org.sonatype.nexus.orient.DatabaseInstance"));
    assertFalse(script.contains("import org.sonatype.nexus.orient.DatabaseInstanceNames"));
    assertFalse(script.contains("import org.sonatype.nexus.security.config.SecurityConfigurationManager"));
    assertFalse(script.contains("import com.orientechnologies.orient.core.sql.query.OSQLSynchQuery"));
    assertFalse(script.contains("DatabaseInstance.class.name,"));
    assertFalse(script.contains("SecurityConfigurationManager.class.name, 'default'"));
    assertFalse(script.contains("ClassLoader.class.name, 'nexus-uber'"));
    assertFalse(script.contains("ClassLoader.class"));
    assertFalse(script.contains("java.io.InputStream.class"));
    assertFalse(script.contains("catch (Throwable"));
    assertFalse(script.contains("new LinkedHashSet"));
  }

  @Test
  void securityExportScriptReceivesSourceMetadataEngine() throws Exception {
    FakeNexus nexus = new FakeNexus(true);

    client(nexus).readInventory();

    Map<String, Object> request = OBJECT_MAPPER.readValue(nexus.securityExportRequestBody, Map.class);
    assertEquals("DATASTORE_H2", request.get("metadataEngine"));
  }

  @Test
  void sourceProfileScriptGuardsNullApplicationStatusSource() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("SOURCE_PROFILE_PROBE_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);

    assertTrue(script.contains("container.lookup('org.sonatype.nexus.common.app.ApplicationStatusSource')"));
    assertTrue(script.contains("applicationStatus == null ? null : applicationStatus.getSystemStatus()"));
    assertTrue(script.contains("not actionable migration warnings"));
    assertFalse(script.contains("def status = applicationStatus.getSystemStatus()"));
    assertFalse(script.contains("ApplicationStatusSource did not return system status"));
    assertFalse(script.contains("version probe failed:"));
    assertFalse(script.contains("import org.sonatype.nexus.common.app.ApplicationStatusSource"));
  }

  @Test
  void sourceProfileScriptDetectsDatastoreFromComponentConnection() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("SOURCE_PROFILE_PROBE_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);

    assertTrue(script.contains("container.lookup('org.sonatype.nexus.datastore.api.DataStoreManager')"));
    assertTrue(script.contains("jdkClass('javax.sql.DataSource')"));
    assertTrue(script.contains("datastore.openConnection()"));
    assertTrue(script.contains("inspectConnection(connection, 'DataStoreManager')"));
    assertTrue(script.contains("out.metadataEngine = 'DATASTORE_H2'"));
    assertTrue(script.contains("out.metadataEngine = 'DATASTORE_POSTGRESQL'"));
    assertTrue(script.contains("composer: 'COMPOSER'"));
    assertTrue(script.contains("swift: 'SWIFT'"));
    assertTrue(script.contains("conda: 'CONDA'"));
    assertTrue(script.contains("def inspectSwiftShape = { tableNames ->"));
    assertTrue(script.contains("archiveAssetPath: false"));
    assertTrue(script.contains("manifestShape: false"));
    assertTrue(script.contains("swiftAssetAttributes: false"));
    assertTrue(script.contains("signatureAttributes: false"));
    assertTrue(script.contains("sha256Checksum: false"));
    assertTrue(script.contains("value instanceof byte[]"));
    assertTrue(script.contains("def swiftAttributes = (assetAttributes.contains"));
    assertTrue(script.contains("def archiveAsset = (pathParts.length == 3"));
    assertTrue(script.contains("def manifestAsset = ((path.endsWith"));
    assertTrue(script.contains("def knownSignatureKey = (attributes.contains"));
    assertTrue(script.contains("kind == 'package_archive'"));
    assertTrue(script.contains("kind == 'package_manifest'"));
    assertTrue(script.contains("limit 512"));
    assertTrue(script.contains("Swift datastore content shape probe failed:"));
    assertTrue(script.contains("def inspectCondaShape = { tableNames ->"));
    assertTrue(script.contains("packageAssetPath: false"));
    assertTrue(script.contains("path.endsWith('.conda') || path.endsWith('.tar.bz2')"));
    assertTrue(script.contains("Conda datastore content shape probe failed:"));
    assertTrue(script.contains("apt: 'APT'"));
    assertTrue(script.contains("def inspectAptShape = { tableNames ->"));
    assertTrue(script.contains("parts.length >= 4"));
    assertTrue(script.contains("aptAssetAttributes: false"));
    assertTrue(script.contains("APT datastore content shape probe failed:"));
    assertTrue(script.contains("alpine: 'ALPINE'"));
    assertTrue(script.contains("def inspectAlpineShape = { tableNames ->"));
    assertTrue(script.contains("alpineAssetAttributes: false"));
    assertTrue(script.contains("componentIdentity: false"));
    assertTrue(script.contains("parts.length != 4"));
    assertTrue(script.contains("Alpine datastore content shape probe failed:"));
    assertTrue(script.contains("r: 'R'"));
    assertTrue(script.contains("def inspectRShape = { tableNames ->"));
    assertTrue(script.contains("sourcePackageAssetPath: false"));
    assertTrue(script.contains("rAssetAttributes: false"));
    assertTrue(script.contains("sourceChecksum: false"));
    assertTrue(script.contains("checksums.contains('\"sha1\"')"));
    assertTrue(script.contains("R datastore content shape probe failed:"));
    assertTrue(script.contains("huggingface: 'HUGGINGFACE'"));
    assertTrue(script.contains("def inspectHuggingFaceShape = { tableNames ->"));
    assertTrue(script.contains("resolveAssetPath: false"));
    assertTrue(script.contains("componentCommit: false"));
    assertTrue(script.contains("resolveAssetCount: 0"));
    assertTrue(script.contains("Hugging Face datastore content shape probe failed:"));
    assertFalse(script.contains("+ ' '\n                      + fingerprintText"));
    assertFalse(script.contains("javax.sql.DataSource.class"));
    assertFalse(script.contains("catch (Throwable"));
    assertFalse(script.contains(" as Set"));
    assertFalse(script.contains("new File("));
    assertFalse(script.contains("nexus-store.properties"));
  }

  @Test
  void sourceProfileScriptRecognizesFullSwiftArchiveSemver() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("SOURCE_PROFILE_PROBE_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);
    String marker = "pathParts[2] ==~ /";
    int regexStart = script.indexOf(marker);
    assertTrue(regexStart >= 0);
    regexStart += marker.length();
    int regexEnd = script.indexOf("/\n", regexStart);
    assertTrue(regexEnd > regexStart);
    String archiveRegex = script.substring(regexStart, regexEnd);

    assertTrue("1.0.0.zip".matches(archiveRegex));
    assertTrue("1.0.0-beta.1+build.5.zip".matches(archiveRegex));
    assertTrue("1.0.0+linux.zip.zip".matches(archiveRegex));
    assertFalse("1.0.zip".matches(archiveRegex));
  }

  @Test
  void sourceProfileScriptKeepsLegacyGroovyCompatibleBooleanContinuations() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("SOURCE_PROFILE_PROBE_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);

    assertTrue(script.contains("def recipeFile = (parts.length >= 9\n"));
    assertTrue(script.contains("&& parts[7] == 'files')"));
    assertTrue(script.contains("def packageFile = (parts.length >= 13\n"));
    assertTrue(script.contains("&& parts[11] == 'files')"));
    assertFalse(script.contains("def recipeFile = parts.length >= 9\n"));
    assertFalse(script.contains("def packageFile = parts.length >= 13\n"));
    assertTrue(script.contains("valid = (valid && oid != null"));
    assertTrue(script.contains("&& sums instanceof Map && String.valueOf(sums.sha256) == oid)"));
    // Older Nexus Groovy/ASM versions cannot decompile JDK 25 Exception/Number classes.
    assertFalse(script.contains("catch (Exception "));
    assertTrue(script.contains("jdkClass('java.lang.Number').isInstance(size)"));
  }

  @Test
  void repositoryDataScriptPagesAssetsByBucketAndNameCursor() throws Exception {
    var field = NexusRestClient.class.getDeclaredField("LOCAL_REPOSITORY_DATA_EXPORT_SCRIPT");
    field.setAccessible(true);
    String script = (String) field.get(null);

    assertTrue(script.contains("loadClass('org.sonatype.nexus.orient.DatabaseInstance')"));
    assertTrue(script.contains("loadClass('org.sonatype.nexus.orient.DatabaseInstanceNames')"));
    assertTrue(script.contains("metadataEngine.startsWith('DATASTORE')"));
    assertTrue(script.contains("repositoryFormat"));
    assertTrue(script.contains("composer: 'COMPOSER'"));
    assertTrue(script.contains("_CONTENT_REPOSITORY"));
    assertTrue(script.contains("_ASSET_BLOB"));
    assertTrue(script.contains("def sourcePathCursor = { value ->"));
    assertTrue(script.contains("def repositoryRelativePath = { value ->"));
    assertTrue(script.contains("def datastoreAfterPath = sourcePathCursor(afterPath)"));
    assertTrue(script.contains("path: path,"));
    assertTrue(script.contains("nextAfterPath: repositoryRelativePath(lastPath)"));
    assertTrue(script.contains("where bucket = ? and name > ? order by name limit"));
    // An unbounded first page sorts the whole OrientDB bucket instead of using asset_bucket_name_idx.
    assertFalse(script.contains("where bucket = ? order by name limit"));
    assertTrue(script.contains("def changedSinceOrient = { asset ->"));
    assertTrue(script.contains("def changedSinceDatastore = { row ->"));
    assertTrue(script.contains("asset.field('blob_updated')"));
    assertTrue(script.contains("asset.field('blob_created')"));
    assertTrue(script.contains("blobUpdated == null && blobCreated == null"));
    assertTrue(script.contains("nextAfterPath = text(asset.field('name'))"));
    assertTrue(script.contains("complete = batch.size() < pageSize"));
    assertFalse(script.contains("blob_updated >= ?"));
    assertFalse(script.contains("blob_created >= ?"));
    assertTrue(script.contains("def instantClass = jdkClass('java.time.Instant')"));
    assertTrue(script.contains("def parseInstant = { value ->"));
    assertTrue(script.contains("new JsonSlurper().parseText(args)"));
    assertFalse(script.contains("import org.sonatype.nexus.orient.DatabaseInstance"));
    assertFalse(script.contains("import org.sonatype.nexus.orient.DatabaseInstanceNames"));
    assertFalse(script.contains("import com.orientechnologies.orient.core.sql.query.OSQLSynchQuery"));
    assertFalse(script.contains("import java.time.Instant"));
    assertFalse(script.contains("Date.from(Instant.parse(since))"));
    assertFalse(script.contains("Math.max"));
    assertFalse(script.contains("new LinkedHashMap"));
    assertFalse(script.contains("catch (Throwable"));
  }

  @Test
  void readsRepositoryDataPageFromSourceScriptApi() throws Exception {
    RepositoryDataFakeNexus nexus = new RepositoryDataFakeNexus();
    NexusRestClient client = new NexusRestClient(
        "http://source.example/",
        "admin",
        "secret",
        OBJECT_MAPPER,
        false,
        nexus::send);

    NexusRestClient.RepositoryAssetPage page;
    try (NexusRestClient.RepositoryDataScriptSession session = client.openRepositoryDataScript()) {
      page = session.readPage("maven-releases", "maven2", "UNKNOWN", "com/acme/demo", 1000, null);
    }

    assertEquals("maven-releases", page.repositoryName());
    assertEquals("com/acme/demo", page.afterPath());
    assertEquals("com/acme/demo/1.0/demo-1.0.jar", page.nextAfterPath());
    assertTrue(page.complete());
    assertEquals(1, page.assets().size());
    assertEquals("com.acme", page.assets().get(0).namespace());
    assertEquals("demo", page.assets().get(0).name());
    assertEquals("1.0", page.assets().get(0).version());
    Map<String, Object> request = OBJECT_MAPPER.readValue(nexus.lastRunBody, Map.class);
    assertEquals("maven2", request.get("repositoryFormat"));
    assertEquals("UNKNOWN", request.get("metadataEngine"));
    assertTrue(nexus.scriptDeleted);
  }

  @Test
  void dockerManifestAssetDownloadsRequestSchema2ManifestMediaTypes() {
    String accept = NexusRestClient.repositoryAssetAccept("v2/team/app/manifests/latest");

    assertTrue(accept.contains("application/vnd.docker.distribution.manifest.v2+json"));
    assertTrue(accept.contains("application/vnd.oci.image.manifest.v1+json"));
    assertEquals("*/*", NexusRestClient.repositoryAssetAccept("v2/team/app/blobs/sha256:abc"));
  }

  @Test
  void readsSelectedDetailsConcurrentlyInSummaryOrderAndPropagatesErrors() throws Exception {
    var fake = new FakeNexus(false);
    var started = new java.util.concurrent.CountDownLatch(2);
    var requests = java.util.concurrent.ConcurrentHashMap.<String>newKeySet();
    try (var client = new NexusRestClient("http://source.example/", "admin", "secret", OBJECT_MAPPER, false, request -> {
      String path = request.uri().getPath();
      if (path.equals("/service/rest/v1/repositories")) {
        return FakeNexus.json(200, List.of("first", "second", "skip", "broken").stream()
            .map(name -> Map.of("name", name, "format", "raw", "type", "hosted")).toList());
      }
      if (path.startsWith("/service/rest/v1/repositories/raw/hosted/")) {
        String name = path.substring(path.lastIndexOf('/') + 1);
        requests.add(name);
        if (name.equals("broken")) throw new IOException("source unavailable");
        started.countDown();
        if (!started.await(5, java.util.concurrent.TimeUnit.SECONDS)) throw new IOException("serial lookup");
        return FakeNexus.json(200, Map.of("name", name));
      }
      return fake.send(request);
    })) {
      var inventory = client.readInventory(List.of("first", "second"));
      assertEquals(java.util.Set.of("first", "second"), requests);
      assertEquals("first", inventory.repositories().get(0).detail().get("name"));
      assertEquals("second", inventory.repositories().get(1).detail().get("name"));
      assertTrue(inventory.repositories().get(2).detail().isEmpty());
      assertThrows(IOException.class, () -> client.readInventory());
    }
  }

  private static NexusRestClient client(FakeNexus nexus) {
    return new NexusRestClient(
        "http://source.example/",
        "admin",
        "secret",
        OBJECT_MAPPER,
        false,
        nexus::send);
  }

  private static final class FakeNexus {
    private int routingStatus = 200;
    private List<Map<String, Object>> routingRules = List.of();
    private final boolean scriptApiEnabled;
    private boolean scriptDeleted;
    private String usersPath;
    private String rolesPath;
    private String securityExportRequestBody = "{}";
    private int scriptCreates;
    private int scriptRuns;
    private String profileRunContentType = "";
    private boolean emptyStatusBody;
    private boolean nullValuedPrivilege;

    private FakeNexus(boolean scriptApiEnabled) {
      this.scriptApiEnabled = scriptApiEnabled;
    }

    private HttpTextResponse send(HttpRequest request) throws IOException {
      String method = request.method();
      String path = request.uri().getPath();
      if (request.uri().getRawQuery() != null) {
        path += "?" + request.uri().getRawQuery();
      }
      if ("GET".equals(method) && "/service/rest/v1/status".equals(path)) {
        if (emptyStatusBody) {
          return empty(204);
        }
        return json(200, Map.of("version", "3.77.2-02"));
      }
      if ("GET".equals(method) && "/service/rest/v1/routing-rules".equals(path)) {
        return json(routingStatus, routingRules);
      }
      if ("GET".equals(method) && "/service/rest/v1/repositories".equals(path)) {
        return json(200, List.of());
      }
      if ("GET".equals(method) && "/service/rest/v1/blobstores".equals(path)) {
        return json(200, List.of());
      }
      if ("GET".equals(method) && "/service/rest/v1/security/users?source=default".equals(path)) {
        usersPath = path;
        return json(200, List.of(
            Map.of(
                "userId", "alice",
                "source", "default",
                "roles", List.of("nx-admin")),
            Map.of(
                "userId", "ldap-user",
                "source", "LDAP",
                "roles", List.of("nx-anonymous"))));
      }
      if ("GET".equals(method) && "/service/rest/v1/security/roles?source=default".equals(path)) {
        rolesPath = path;
        return json(200, List.of(
            Map.of(
                "id", "nx-admin",
                "name", "nx-admin",
                "source", "default",
                "privileges", List.of("nx-all"),
                "roles", List.of()),
            Map.of(
                "id", "ldap-role",
                "name", "ldap-role",
                "source", "LDAP",
                "privileges", List.of(),
                "roles", List.of())));
      }
      if ("GET".equals(method) && "/service/rest/v1/security/privileges".equals(path)) {
        if (nullValuedPrivilege) {
          LinkedHashMap<String, Object> privilege = new LinkedHashMap<>();
          privilege.put("name", "nx-pro-example");
          privilege.put("description", null);
          privilege.put("type", "application");
          privilege.put("readOnly", true);
          privilege.put("domain", "pro-example");
          privilege.put("actions", List.of("read"));
          return json(200, List.of(privilege));
        }
        return json(200, List.of());
      }
      if ("GET".equals(method) && "/service/rest/v1/security/content-selectors".equals(path)) {
        return json(200, List.of());
      }
      if ("GET".equals(method) && "/service/rest/v1/security/realms/active".equals(path)) {
        return json(200, List.of("NexusAuthenticatingRealm"));
      }
      if ("GET".equals(method) && "/service/rest/v1/security/anonymous".equals(path)) {
        return json(200, Map.of("enabled", false));
      }
      if ("POST".equals(method) && "/service/rest/v1/script".equals(path)) {
        if (!scriptApiEnabled) {
          return json(410, Map.of("message", "scripts disabled"));
        }
        scriptCreates++;
        return empty(204);
      }
      if ("POST".equals(method)
          && path.startsWith("/service/rest/v1/script/")
          && path.endsWith("/run")) {
        scriptRuns++;
        if (scriptRuns == 1) {
          profileRunContentType = request.headers()
              .firstValue("Content-Type")
              .orElse("");
          String result = OBJECT_MAPPER.writeValueAsString(Map.of(
              "nexusVersion", "3.77.2-02",
              "metadataEngine", "DATASTORE_H2",
              "datastore", Map.of(
                  "jdbcProduct", "H2 2.3.232",
                  "jdbcUrl", "jdbc:h2:file:/nexus-data/db/nexus"),
              "repositorySchema", Map.of(
                  "columns", List.of("ID", "NAME", "RECIPE_NAME", "ATTRIBUTES")),
              "warnings", List.of()));
          return json(200, Map.of("name", "source-profile", "result", result));
        }
        securityExportRequestBody = bodyString(request).orElse("");
        String result = OBJECT_MAPPER.writeValueAsString(Map.of(
            "users", List.of(Map.of(
                "userId", "alice",
                "source", "default",
                "passwordHash", "$shiro1$SHA-512$hash")),
            "apiKeys", List.of(Map.of(
                "domain", "NpmToken",
                "api_key", "alice-token",
                "primary_principal", "alice",
                "principals", Map.of(
                    "primaryPrincipal", "alice",
                    "realmNames", List.of("NexusAuthenticatingRealm")))),
            "legacyUserTokens", Map.of("count", 3, "users", List.of("carol", "dave"))));
        return json(200, Map.of("name", "password-export", "result", result));
      }
      if ("DELETE".equals(method) && path.startsWith("/service/rest/v1/script/")) {
        scriptDeleted = true;
        return empty(204);
      }
      return json(404, Map.of("message", "not found", "path", path));
    }

    private static HttpTextResponse json(int status, Object body) throws IOException {
      return new HttpTextResponse(status, OBJECT_MAPPER.writeValueAsString(body));
    }

    private static HttpTextResponse empty(int status) {
      return new HttpTextResponse(status, "", Map.of("Server", List.of("Nexus/3.77.2-02 (COMMUNITY)")));
    }
  }

  private static Optional<String> bodyString(HttpRequest request) {
    return request.bodyPublisher().map(NexusRestClientTest::bodyString);
  }

  private static String bodyString(HttpRequest.BodyPublisher publisher) {
    StringBuilder body = new StringBuilder();
    CompletableFuture<Void> complete = new CompletableFuture<>();
    publisher.subscribe(new Flow.Subscriber<>() {
      @Override
      public void onSubscribe(Flow.Subscription subscription) {
        subscription.request(Long.MAX_VALUE);
      }

      @Override
      public void onNext(ByteBuffer item) {
        body.append(StandardCharsets.UTF_8.decode(item.duplicate()));
      }

      @Override
      public void onError(Throwable throwable) {
        complete.completeExceptionally(throwable);
      }

      @Override
      public void onComplete() {
        complete.complete(null);
      }
    });
    complete.join();
    return body.toString();
  }

  private static final class RepositoryDataFakeNexus {
    private boolean scriptDeleted;
    private String lastRunBody = "{}";

    private HttpTextResponse send(HttpRequest request) throws IOException {
      String method = request.method();
      String path = request.uri().getPath();
      if ("POST".equals(method) && "/service/rest/v1/script".equals(path)) {
        return new HttpTextResponse(204, "");
      }
      if ("POST".equals(method)
          && path.startsWith("/service/rest/v1/script/")
          && path.endsWith("/run")) {
        lastRunBody = bodyString(request).orElse("");
        LinkedHashMap<String, Object> asset = new LinkedHashMap<>();
        asset.put("repositoryName", "maven-releases");
        asset.put("assetId", "#45:1");
        asset.put("componentId", "#44:1");
        asset.put("path", "com/acme/demo/1.0/demo-1.0.jar");
        asset.put("format", "maven2");
        asset.put("namespace", "com.acme");
        asset.put("name", "demo");
        asset.put("version", "1.0");
        asset.put("contentType", "application/java-archive");
        asset.put("size", 123L);
        asset.put("sourceBlobRef", "default@abc");
        String result = OBJECT_MAPPER.writeValueAsString(Map.of(
            "repositoryName", "maven-releases",
            "afterPath", "com/acme/demo",
            "nextAfterPath", "com/acme/demo/1.0/demo-1.0.jar",
            "complete", true,
            "warnings", List.of(),
            "assets", List.of(asset)));
        return new HttpTextResponse(200, OBJECT_MAPPER.writeValueAsString(Map.of(
            "name", "repository-data-export",
            "result", result)));
      }
      if ("DELETE".equals(method) && path.startsWith("/service/rest/v1/script/")) {
        scriptDeleted = true;
        return new HttpTextResponse(204, "");
      }
      return new HttpTextResponse(404, OBJECT_MAPPER.writeValueAsString(Map.of("message", "not found")));
    }
  }

}
