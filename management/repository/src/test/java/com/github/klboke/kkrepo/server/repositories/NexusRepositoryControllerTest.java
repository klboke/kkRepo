package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.persistence.jdbc.api.AptRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.AlpineRegistryDao;
import com.github.klboke.kkrepo.server.alpine.AlpineSigningService;
import com.github.klboke.kkrepo.server.yum.YumSigningService;
import com.github.klboke.kkrepo.persistence.jdbc.api.ProxyStateDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao;
import com.github.klboke.kkrepo.server.apt.AptSigningService;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.server.ResponseStatusException;

class NexusRepositoryControllerTest {
  private final RepositoryService service = RepositoryServiceTest.emptyService();
  private final SecurityManagementService security = mock(SecurityManagementService.class);
  private final NexusRepositoryController controller = new NexusRepositoryController(service,
      security, new StorageStatisticsService(mock(StorageStatisticsDao.class)));
  private final MockHttpServletRequest request = new MockHttpServletRequest();

  @BeforeEach
  void authenticated() {
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, new AuthenticatedSubject(
        "Local", "admin", "local", null, new PermissionSubject("Local", "admin", Set.of(), null)));
    when(security.decide(any(PermissionSubject.class), any(RepositoryPermission.class))).thenReturn(AccessDecision.allow());
    when(security.decide(any(PermissionSubject.class), anyString())).thenReturn(AccessDecision.allow());
  }

  @Test
  void stagingSessionDelegatesToListAndGetWithoutCatalogAccess() {
    NexusStagingRepositoryView staging = mock(NexusStagingRepositoryView.class);
    controller.setStagingRepositoryView(staging);
    request.setParameter("stagingSession", "7");
    when(staging.repositories("7", request)).thenReturn(List.of(Map.of("name", "raw-hosted")));
    when(staging.repository("7", "raw-hosted", request))
        .thenReturn(Map.of("name", "raw-hosted"));

    assertEquals(List.of(Map.of("name", "raw-hosted")), controller.list(request));
    assertEquals(Map.of("name", "raw-hosted"), controller.get("raw-hosted", request));

    verifyNoInteractions(security);
  }

  private static Map<String, Object> config(String name) {
    var body = new LinkedHashMap<String, Object>();
    body.put("name", name);
    body.put("online", true);
    body.put("storage", Map.of("blobStoreName", "default", "writePolicy", "ALLOW", "strictContentTypeValidation", true));
    return body;
  }

  private static Map<String, Object> proxy() {
    var body = config("remote");
    body.put("proxy", Map.of("remoteUrl", "https://example.org/", "contentMaxAge", -1, "metadataMaxAge", 21));
    body.put("negativeCache", Map.of("enabled", true, "timeToLive", 12));
    body.put("httpClient", Map.of("blocked", true, "authentication", Map.of(
        "type", "username", "username", "service", "password", "sentinel-secret")));
    return body;
  }

  @Test
  void aptHostedUsesWriteOnlyKeysAndOnlyRepublishesChangedSettingsOrKeys() {
    var registry = mock(AptRegistryDao.class);
    var signing = mock(AptSigningService.class);
    service.setAptRegistry(registry);
    service.setSigningServices(signing, null, null);
    var body = config("debs");
    body.put("apt", Map.of("distribution", "stable"));
    body.put("aptSigning", Map.of("keypair", "fixture-armor", "passphrase", "fixture-pass"));
    var parsed = NexusRepositoryRequest.parse(RepositoryRecipes.byName("apt-hosted").orElseThrow(), null, body);
    assertFalse(parsed.toString().contains("fixture-"));
    assertEquals(HttpStatus.CREATED, controller.create("apt", "hosted", body, request).getStatusCode());
    long id = service.get("debs").id();
    verify(signing).importIfChanged(id, "fixture-armor", "fixture-pass");
    var detail = controller.getSettings("apt", "hosted", "debs", request);
    assertEquals(Map.of("distribution", "stable"), detail.get("apt"));
    assertEquals(Map.of("keypair", "****"), detail.get("aptSigning"));
    assertFalse(controller.settings(request).toString().contains("fixture-"));

    controller.update("apt", "hosted", "debs", detail, request);
    verifyNoMoreInteractions(signing);
    body.put("online", false);
    controller.update("apt", "hosted", "debs", body, request);
    verify(registry, never()).markSuiteDirty(anyLong(), anyString(), any());

    when(registry.listDistributions(id)).thenReturn(List.of("stable", "oldstable"));
    when(signing.importIfChanged(id, "next", null)).thenReturn(true);
    body.put("aptSigning", Map.of("keypair", "next"));
    controller.update("apt", "hosted", "debs", body, request);
    verify(registry).markSuiteDirty(eq(id), eq("stable"), any());
    verify(registry).markSuiteDirty(eq(id), eq("oldstable"), any());
    body.remove("aptSigning");
    body.put("apt", Map.of("distribution", "bookworm"));
    controller.update("apt", "hosted", "debs", body, request);
    verify(registry).markSuiteDirty(eq(id), eq("bookworm"), any());
  }

  @Test
  void rejectsMisplacedOrInvalidSigningInputsAndDoesNotEchoSecrets() {
    var body = config("debs");
    body.put("apt", Map.of("distribution", "stable"));
    for (var invalid : List.of(Map.of(), Map.of("keypair", "  "), Map.of("keypair", "****"),
        Map.of("keypair", "key", "passphrase", 3))) {
      body.put("aptSigning", invalid);
      assertThrows(ResponseStatusException.class, () -> controller.create("apt", "hosted", body, request));
    }
    body.put("aptSigning", Map.of("keypair", "****", "passphrase", "other"));
    assertThrows(ResponseStatusException.class, () -> controller.update("apt", "hosted", "debs", body, request));
    body.remove("aptSigning");
    for (String key : List.of("yumSigning", "alpineSigning", "aptSigningRepositories", "yumSigningRepositories")) {
      body.put(key, Map.of("keypair", "private-fixture"));
      assertThrows(ResponseStatusException.class, () -> controller.create("apt", "hosted", body, request));
      body.remove(key);
    }
    var signing = mock(AptSigningService.class);
    service.setSigningServices(signing, null, null);
    body.put("aptSigning", Map.of("keypair", "private-fixture"));
    assertThrows(ResponseStatusException.class, () -> controller.create("yum", "hosted", body, request));
    when(signing.importIfChanged(anyLong(), eq("private-fixture"), isNull()))
        .thenThrow(new IllegalArgumentException("private-fixture"));
    var failure = assertThrows(RepositoryValidationException.class,
        () -> controller.create("apt", "hosted", body, request));
    assertEquals("Invalid APT signing key or passphrase", failure.getMessage());
  }

  @Test
  void proxyAptSigningEnablesResignAndDoesNotRebuildOnReplay() {
    var registry = mock(AptRegistryDao.class);
    var signing = mock(AptSigningService.class);
    service.setAptRegistry(registry);
    service.setSigningServices(signing, null, null);
    var input = proxy();
    input.put("apt", Map.of("distribution", "stable", "flat", false));
    input.put("aptSigning", Map.of("keypair", "fixture", "passphrase", "pass"));
    controller.create("apt", "proxy", input, request);
    var repo = service.get("remote");
    assertEquals("RESIGN", repo.apt().metadataMode());
    verify(signing).importIfChanged(repo.id(), "fixture", "pass");
    var settings = controller.getSettings("apt", "proxy", "remote", request);
    assertEquals(Map.of("keypair", "****"), settings.get("aptSigning"));
    controller.update("apt", "proxy", "remote", settings, request);
    controller.update("apt", "proxy", "remote", input, request);
    verify(registry, never()).markSuiteDirty(anyLong(), anyString(), any());
    input.put("apt", Map.of("distribution", "stable", "flat", true));
    assertThrows(RepositoryValidationException.class,
        () -> controller.update("apt", "proxy", "remote", input, request));
  }

  @Test
  void enablingAptProxySigningWaitsForTheFirstVerifiedProjection() {
    var registry = mock(AptRegistryDao.class);
    var signing = mock(AptSigningService.class);
    service.setAptRegistry(registry);
    service.setSigningServices(signing, null, null);
    var input = proxy();
    input.put("apt", Map.of("distribution", "stable", "flat", false));
    controller.create("apt", "proxy", input, request);
    var repo = service.get("remote");
    assertEquals("PASSTHROUGH", repo.apt().metadataMode());
    when(signing.importIfChanged(repo.id(), "fixture", null)).thenReturn(true);
    input.put("aptSigning", Map.of("keypair", "fixture"));
    controller.update("apt", "proxy", "remote", input, request);
    assertEquals("RESIGN", service.get("remote").apt().metadataMode());
    verify(registry, never()).markSuiteDirty(anyLong(), anyString(), any());
  }

  @Test
  void yumSigningIsWriteOnlyOnProxyAndGroupAndPreservedByUnrelatedUpdates() {
    var signing = mock(YumSigningService.class);
    service.setSigningServices(null, null, signing);
    var remote = proxy();
    var group = config("group");
    group.put("group", Map.of("memberNames", List.of("remote")));
    for (var input : List.of(remote, group)) {
      String type = input == remote ? "proxy" : "group";
      String name = (String) input.get("name");
      input.put("yumSigning", Map.of("keypair", "fixture", "passphrase", "pass"));
      controller.create("yum", type, input, request);
      long id = service.get(name).id();
      verify(signing).importKey(id, "fixture", "pass");
      var detail = controller.getSettings("yum", type, name, request);
      assertEquals(Map.of("keypair", "****"), detail.get("yumSigning"));
      controller.update("yum", type, name, detail, request);
      input.put("yumSigning", Map.of("keypair", "rotated"));
      controller.update("yum", type, name, input, request);
      verify(signing).importKey(id, "rotated", null);
      input.remove("yumSigning");
      controller.update("yum", type, name, input, request);
      assertEquals(detail.get("yumSigning"), controller.getSettings("yum", type, name, request).get("yumSigning"));
    }
    verifyNoMoreInteractions(signing);
    var hosted = config("hosted");
    hosted.put("yumSigning", Map.of("keypair", "fixture"));
    assertThrows(ResponseStatusException.class, () -> controller.create("yum", "hosted", hosted, request));
    assertFalse(controller.settings(request).toString().contains("fixture"));
  }

  @Test
  void alpineProxyKeepsUpstreamTrustSeparateFromTheLocalSigner() throws Exception {
    var registry = mock(AlpineRegistryDao.class);
    var signing = mock(AlpineSigningService.class);
    service.setAlpineRegistry(registry);
    service.setSigningServices(null, signing, null);
    var input = proxy();
    input.put("alpineSigning", Map.of("keypair", "invalid"));
    assertThrows(ResponseStatusException.class, () -> controller.create("alpine", "proxy", input, request));
    String pem = "-----BEGIN PRIVATE KEY-----\nZml4dHVyZQ==\n-----END PRIVATE KEY-----";
    input.put("alpineSigning", Map.of("keypair", pem));
    assertThrows(RepositoryValidationException.class, () -> controller.create("alpine", "proxy", input, request));
    input.put("online", false);
    controller.create("alpine", "proxy", input, request);
    var repository = service.get("remote");
    assertEquals("RESIGN", repository.alpine().metadataMode());
    assertTrue(repository.alpine().verifyUpstreamSignatures());
    verify(signing).importIfChanged(repository.id(), pem, null, "RSA");
    var detail = controller.getSettings("alpine", "proxy", "remote", request);
    assertEquals(Map.of("keypair", "****"), detail.get("alpineSigning"));
    controller.update("alpine", "proxy", "remote", detail, request);
    verifyNoMoreInteractions(signing);
    verify(registry, never()).listSuites(anyLong());
    input.put("online", true);
    input.put("alpine", Map.of("upstreamPublicKeys", List.of("public fixture")));
    assertThrows(RepositoryValidationException.class, () -> controller.update("alpine", "proxy", "remote", input, request));
    var generator = java.security.KeyPairGenerator.getInstance("RSA");
    generator.initialize(2048);
    String publicKey = "filename=fixture.rsa.pub\n-----BEGIN PUBLIC KEY-----\n"
        + java.util.Base64.getEncoder().encodeToString(generator.generateKeyPair().getPublic().getEncoded())
        + "\n-----END PUBLIC KEY-----";
    input.put("alpine", Map.of("upstreamPublicKeys", List.of(publicKey)));
    when(registry.listSuites(repository.id())).thenReturn(List.of(
        new AlpineRegistryDao.SuiteState(repository.id(), "v3.23/main/x86_64", 0, null, 0, 0, null, null, null, null)));
    controller.update("alpine", "proxy", "remote", input, request);
    assertTrue(service.get("remote").online());
    verify(registry).listSuites(repository.id());
    verify(registry, never()).markSuiteDirty(anyLong(), anyString(), any());
  }

  @Test
  void everyRegisteredRecipeSupportsTheManagementLifecycle() {
    var created = new java.util.ArrayDeque<String>();
    var recipes = RepositoryRecipes.list().stream()
        .sorted(java.util.Comparator.comparing(recipe -> recipe.name().endsWith("-group"))).toList();
    for (var recipe : recipes) {
      String name = recipe.name();
      String format = recipe.format().name().toLowerCase(java.util.Locale.ROOT);
      String type = recipe.type().name().toLowerCase(java.util.Locale.ROOT);
      String path = format.equals("maven2") ? "maven" : format;
      var body = config(name);
      body.put("online", false);
      if (type.equals("group")) body.put("group", Map.of("memberNames", List.of(format + "-hosted")));
      if (type.equals("proxy")) {
        body.put("proxy", Map.of("remoteUrl", format.equals("swift") ? "https://github.com/" : "https://example.org/"));
        body.put("httpClient", Map.of("blocked", true));
      }
      if (path.equals("maven")) body.put("maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "STRICT"));
      if (path.equals("apt")) body.put("apt", Map.of("distribution", "stable"));
      assertEquals(HttpStatus.CREATED, controller.create(path, type, body, request).getStatusCode(), name);
      created.push(name);
      var detail = controller.getSettings(path, type, name, request);
      assertEquals(format, detail.get("format"), name);
      assertEquals(type, detail.get("type"), name);
      assertEquals(HttpStatus.NO_CONTENT, controller.update(path, type, name, detail, request).getStatusCode(), name);
      assertEquals(detail, controller.getSettings(path, type, name, request), name);
    }
    assertEquals(recipes.size(), controller.settings(request).size());
    while (!created.isEmpty()) assertEquals(HttpStatus.NO_CONTENT, controller.delete(created.pop(), request).getStatusCode());
    assertTrue(service.list().isEmpty());
  }

  @Test
  void yumSettingsRoundTripAndPartialUpdatesPreserveTheOtherField() {
    var body = config("packages");
    body.put("yum", Map.of("repodataDepth", 2, "deployPolicy", "STRICT"));
    controller.create("yum", "hosted", body, request);
    assertEquals(body.get("yum"), controller.getSettings("yum", "hosted", "packages", request).get("yum"));
    body.put("yum", Map.of("deployPolicy", "permissive"));
    controller.update("yum", "hosted", "packages", body, request);
    assertEquals(Map.of("repodataDepth", 2, "deployPolicy", "PERMISSIVE"),
        controller.getSettings("yum", "hosted", "packages", request).get("yum"));
    for (String invalid : java.util.List.of("invalid", "")) {
      body.put("yum", Map.of("deployPolicy", invalid));
      assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryValidationException.class,
          () -> controller.update("yum", "hosted", "packages", body, request));
    }
    body.put("yum", Map.of("deployPolicy", true));
    assertThrows(ResponseStatusException.class,
        () -> controller.update("yum", "hosted", "packages", body, request));
  }

  @Test
  void nexusPostUsesOneSystemSnapshotAndPutPreservesTheOriginalRoute() {
    var settings = mock(OutboundProxySettings.class);
    service.setOutboundProxySettings(settings, mock(ProxyStateDao.class));
    var enabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "proxy.example.org", 3128, null, null);
    var disabled = new OutboundProxyConfig(OutboundProxyConfig.Type.HTTP, "", 0, null, null);
    when(settings.runtimeProxy()).thenReturn(disabled, enabled, disabled);

    var old = proxy();
    old.put("name", "existing");
    assertEquals(HttpStatus.CREATED, controller.create("raw", "proxy", old, request).getStatusCode());
    assertEquals(Mode.DIRECT, service.get("existing").proxy().outboundProxyMode());

    // The Nexus model has no route selector. Editing an old direct repository must not opt in.
    controller.update("raw", "proxy", "existing", old, request);
    assertEquals(Mode.DIRECT, service.get("existing").proxy().outboundProxyMode());
    assertEquals(HttpStatus.CREATED, controller.create("raw", "proxy", proxy(), request).getStatusCode());
    assertEquals(Mode.INHERIT, service.get("remote").proxy().outboundProxyMode());
    verify(settings, times(2)).runtimeProxy();

    controller.update("raw", "proxy", "remote", proxy(), request);
    assertEquals(Mode.INHERIT, service.get("remote").proxy().outboundProxyMode());
    verify(settings, times(3)).runtimeProxy();
  }

  @Test
  void hostedProxyGroupReadUpdateAndDeletion() {
    var maven = config("releases");
    maven.put("maven", Map.of("versionPolicy", "RELEASE", "layoutPolicy", "STRICT"));
    assertEquals(HttpStatus.CREATED, controller.create("maven", "hosted", maven, request).getStatusCode());
    var summary = controller.get("releases", request);
    assertEquals("maven2", summary.get("format"));
    assertEquals("http://localhost/repository/releases", summary.get("url"));
    assertFalse(summary.containsKey("storage"));
    assertEquals("RELEASE", ((Map<?, ?>) controller.getSettings("maven", "hosted", "releases", request)
        .get("maven")).get("versionPolicy"));
    assertThrows(RepositoryNotFoundException.class, () -> controller.getSettings("raw", "hosted", "releases", request));
    assertThrows(RepositoryNotFoundException.class, () -> controller.update("raw", "hosted", "releases", maven, request));
    assertThrows(RepositoryNotFoundException.class, () -> service.delete("releases", -1L));
    maven.put("online", false);
    assertEquals(HttpStatus.NO_CONTENT, controller.update("maven", "hosted", "releases", maven, request).getStatusCode());
    assertFalse(service.get("releases").online());
    controller.create("raw", "hosted", config("local"), request);
    controller.create("raw", "proxy", proxy(), request);
    var group = config("group");
    group.put("group", Map.of("memberNames", List.of("local", "remote")));
    controller.create("raw", "group", group, request);
    assertEquals(group.get("group"), controller.getSettings("raw", "group", "group", request).get("group"));
    assertEquals(HttpStatus.NO_CONTENT, controller.invalidate("remote", request).getStatusCode());
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryValidationException.class,
        () -> controller.invalidate("releases", request));
    assertEquals(4, controller.list(request).size());
    assertEquals(4, controller.settings(request).size());
    var detail = controller.getSettings("raw", "proxy", "remote", request);
    assertEquals(proxy().get("negativeCache"), detail.get("negativeCache"));
    assertFalse(detail.toString().contains("sentinel-secret"));
    assertTrue(detail.toString().contains("username=service"));
    assertTrue(controller.get("remote", request).get("attributes").toString().contains("remoteUrl"));
    controller.update("raw", "proxy", "remote", detail, request);
    detail.put("proxy", Map.of("remoteUrl", "https://other.example.org/"));
    assertThrows(com.github.klboke.kkrepo.server.runtime.RepositoryValidationException.class,
        () -> controller.update("raw", "proxy", "remote", detail, request));
    assertEquals(HttpStatus.NO_CONTENT, controller.delete("releases", request).getStatusCode());
    assertThrows(RepositoryNotFoundException.class, () -> controller.get("releases", request));
  }

  @Test
  void keepsOciIdentityAndNullableDockerPathRoutingAcrossRefresh() {
    var body = proxy();
    body.put("oci", Map.of("forceBasicAuth", true));
    body.put("ociProxy", Map.of("indexType", "REGISTRY", "indexUrl", "https://index.docker.io"));
    body.put("cosign", Map.of("enforcement", "NONE"));
    body.put("httpClient", Map.of("connection", Map.of("timeout", 60, "retries", 0)));
    controller.create("oci", "proxy", body, request);
    var detail = controller.getSettings("oci", "proxy", "remote", request);
    assertEquals("oci", controller.get("remote", request).get("format"));
    assertNull(((Map<?, ?>) detail.get("oci")).get("pathEnabled"));
    assertTrue(detail.get("httpClient").toString().contains("timeout=60"));
    assertEquals(body.get("cosign"), detail.get("cosign"));
    assertThrows(RepositoryNotFoundException.class, () -> controller.getSettings("docker", "proxy", "remote", request));
    assertThrows(RepositoryNotFoundException.class, () -> controller.update("docker", "proxy", "remote", proxy(), request));
    controller.update("oci", "proxy", "remote", detail, request);
    assertEquals(detail, controller.getSettings("oci", "proxy", "remote", request));
    body.put("cosign", Map.of("enforcement", "REQUIRE"));
    assertThrows(ResponseStatusException.class, () -> controller.update("oci", "proxy", "remote", body, request));
  }

  @Test
  void doesNotAllowRepositoryEditorsToChangeCleanupTargets() {
    var body = proxy();
    when(security.decide(any(PermissionSubject.class), eq("nexus:*"))).thenReturn(AccessDecision.deny("admin only"));
    body.put("cleanup", Map.of("policyNames", List.of("existing")));
    assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
        () -> controller.create("raw", "proxy", body, request)).getStatusCode());
    assertTrue(service.list().isEmpty());
  }

  @Test
  void filtersBothListsAndEnforcesActionAndRecipeOnEveryMutation() {
    controller.create("raw", "hosted", config("private"), request);
    controller.create("raw", "hosted", config("visible"), request);
    when(security.decide(any(PermissionSubject.class), anyString())).thenAnswer(invocation ->
        invocation.getArgument(1).equals("nexus:repository-admin:raw:visible:read")
            ? AccessDecision.allow() : AccessDecision.deny("restricted"));
    when(security.decide(any(PermissionSubject.class), any(RepositoryPermission.class))).thenAnswer(invocation ->
        invocation.getArgument(1, RepositoryPermission.class).repository().equals("private")
            ? AccessDecision.allow() : AccessDecision.deny("restricted"));
    assertEquals(List.of("private"), controller.list(request).stream().map(r -> r.get("name")).toList());
    assertEquals(List.of("visible"), controller.settings(request).stream().map(r -> r.get("name")).toList());
    assertThrows(RepositoryNotFoundException.class,
        () -> controller.getSettings("raw", "hosted", "private", request));
    assertThrows(ResponseStatusException.class, () -> controller.get("visible", request));
    assertThrows(ResponseStatusException.class, () -> controller.create("raw", "hosted", config("other"), request));
    assertThrows(ResponseStatusException.class, () -> controller.update("raw", "hosted", "visible", config("visible"), request));
    assertThrows(ResponseStatusException.class, () -> controller.delete("private", request));
    assertThrows(ResponseStatusException.class, () -> controller.list(new MockHttpServletRequest()));
    assertEquals(HttpStatus.NOT_IMPLEMENTED, assertThrows(ResponseStatusException.class,
        () -> controller.getSettings("unsupported", "hosted", "private", request)).getStatusCode());
  }

  @ParameterizedTest
  @ValueSource(strings = {"raw", "npm", "nuget", "docker", "pypi", "cargo", "apt", "maven"})
  void proxyFieldsRoundTrip(String format) {
    var body = proxy();
    body.put("maven", Map.of("versionPolicy", "MIXED", "layoutPolicy", "STRICT"));
    body.put("docker", Map.of("forceBasicAuth", true));
    body.put("dockerProxy", Map.of("indexType", "REGISTRY"));
    body.put("httpClient", Map.of("blocked", true, "authentication",
        Map.of("type", "bearerToken", "bearerToken", "test-bearer-secret")));
    controller.create(format, "proxy", body, request);
    var detail = controller.getSettings(format, "proxy", "remote", request);
    assertFalse(detail.toString().contains("test-bearer-secret"));
    assertTrue(detail.toString().contains("type=bearerToken"));
    assertEquals(body.get("negativeCache"), detail.get("negativeCache"));
    assertTrue(detail.containsKey(format.equals("nuget") ? "nugetProxy" : format), detail::toString);
  }

  @ParameterizedTest
  @ValueSource(strings = {"raw", "gitlfs", "go", "cargo", "nuget", "r", "pub", "conan", "rubygems", "ansiblegalaxy", "yum"})
  void hostedTemplatesKeepOnlySupportedComponentSettings(String format) {
    var body = config("packages");
    body.put("component", Map.of("proprietaryComponents", true));
    body.put("replication", Map.of("preemptivePullEnabled", true));
    body.put("firewall", Map.of("mode", "QUARANTINE"));
    assertEquals(HttpStatus.CREATED, controller.create(format, "hosted", body, request).getStatusCode());
    var settings = controller.getSettings(format, "hosted", "packages", request);
    boolean ansible = format.equals("ansiblegalaxy");
    var mapper = new ObjectMapper().setSerializationInclusion(JsonInclude.Include.NON_NULL);
    JsonNode created = mapper.valueToTree(settings);
    assertEquals(mapper.valueToTree(ansible ? null : body.get("component")), created.path("component"));
    assertEquals(settings, controller.settings(request).getFirst());
    assertFalse(settings.containsKey("replication"));
    assertFalse(settings.containsKey("firewall"));

    body.remove("component");
    assertEquals(HttpStatus.NO_CONTENT, controller.update(format, "hosted", "packages", body, request).getStatusCode());
    var updated = controller.getSettings(format, "hosted", "packages", request);
    JsonNode replaced = mapper.valueToTree(updated);
    assertEquals(mapper.valueToTree(ansible ? null : Map.of("proprietaryComponents", false)), replaced.path("component"));
    body.put("component", Map.of("proprietaryComponents", true));
    controller.update(format, "hosted", "packages", body, request);
    assertEquals(settings, controller.getSettings(format, "hosted", "packages", request));
    body.put("component", Map.of("proprietaryComponents", false));
    controller.update(format, "hosted", "packages", body, request);
    assertEquals(updated, controller.getSettings(format, "hosted", "packages", request));
  }

  @ParameterizedTest
  @ValueSource(strings = {"proxy", "group"})
  void nonHostedWritesRejectActiveFeaturesWithoutChangingSettings(String type) {
    var body = type.equals("proxy") ? proxy() : config("remote");
    if (type.equals("group")) {
      controller.create("raw", "hosted", config("member"), request);
      body.put("group", Map.of("memberNames", List.of("member")));
    }
    body.put("component", Map.of("proprietaryComponents", false));
    body.put("replication", Map.of("preemptivePullEnabled", false));
    body.put("firewall", Map.of("mode", "DISABLED"));
    controller.create("raw", type, body, request);
    var before = controller.getSettings("raw", type, "remote", request);
    for (var field : List.of(Map.entry("component", Map.of("proprietaryComponents", true)),
        Map.entry("replication", Map.of("preemptivePullEnabled", true)),
        Map.entry("firewall", Map.of("mode", "AUDIT")))) {
      var invalid = new LinkedHashMap<>(body);
      invalid.put(field.getKey(), field.getValue());
      invalid.put("online", false);
      var failure = assertThrows(ResponseStatusException.class,
          () -> controller.update("raw", type, "remote", invalid, request));
      assertEquals(HttpStatus.BAD_REQUEST, failure.getStatusCode());
      assertTrue(failure.getReason().contains(field.getKey()));
      invalid.put("name", "other");
      assertThrows(ResponseStatusException.class, () -> controller.create("raw", type, invalid, request));
    }
    assertEquals(before, controller.getSettings("raw", type, "remote", request));
  }

  @Test
  void validatesNestedRequestsBeforeAnyWrite() throws Exception {
    var mvc = MockMvcBuilders.standaloneSetup(controller).build();
    mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
        "/service/rest/v1/repositories/missing").requestAttr(AuthenticatedSubject.REQUEST_ATTRIBUTE,
            request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE)))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isNotFound());
    assertEquals(HttpStatus.BAD_REQUEST, controller.invalid(new DuplicateKeyException("SQL")).getStatusCode());
    assertEquals(HttpStatus.BAD_REQUEST, controller.invalid(
        new com.github.klboke.kkrepo.server.runtime.RepositoryValidationException("invalid")).getStatusCode());
    assertEquals(HttpStatus.FORBIDDEN, controller.failure(new ResponseStatusException(HttpStatus.FORBIDDEN)).getStatusCode());
    assertEquals("invalid", controller.failure(new ResponseStatusException(HttpStatus.BAD_REQUEST, "invalid"))
        .getBody().getFirst().get("message"));
    var raw = RepositoryRecipes.byName("raw-hosted").orElseThrow();
    for (String key : List.of("online", "name", "storage")) {
      var body = config("test");
      body.remove(key);
      assertThrows(ResponseStatusException.class, () -> NexusRepositoryRequest.parse(raw, null, body));
    }
    for (Object invalid : List.of("yes", 5, List.of())) {
      var body = config("test");
      body.put("online", invalid);
      assertThrows(ResponseStatusException.class, () -> NexusRepositoryRequest.parse(raw, null, body));
    }
    assertThrows(ResponseStatusException.class, () -> NexusRepositoryRequest.parse(raw, "other", config("test")));
    var remote = proxy();
    for (Object invalid : List.of("bad", -2, 0.5, Long.MAX_VALUE)) {
      remote.put("negativeCache", Map.of("timeToLive", invalid));
      assertThrows(ResponseStatusException.class, () -> controller.create("raw", "proxy", remote, request));
    }
    var group = config("empty");
    for (Object invalid : List.of(List.of(), "text", Map.of("memberNames", List.of(2)))) {
      group.put("group", invalid);
      assertThrows(ResponseStatusException.class, () -> controller.create("raw", "group", group, request));
    }
    for (var entry : List.of(Map.entry("cleanup", Map.of("policyNames", List.of(" "))),
        Map.entry("component", Map.of("proprietaryComponents", "true")), Map.entry("aptSigning", Map.of()),
        Map.entry("raw", Map.of("forwardQueryParameters", true)))) {
      var body = config("test");
      body.put(entry.getKey(), entry.getValue());
      assertThrows(ResponseStatusException.class, () -> controller.create("raw", "hosted", body, request));
    }
    assertTrue(service.list().isEmpty());
  }
}
