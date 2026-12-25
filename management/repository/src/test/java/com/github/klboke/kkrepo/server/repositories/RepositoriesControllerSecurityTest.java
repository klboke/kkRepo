package com.github.klboke.kkrepo.server.repositories;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao.RepositoryUsage;
import com.github.klboke.kkrepo.persistence.jdbc.api.StorageStatisticsDao;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionSubject;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipe;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityDao;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;
import com.github.klboke.kkrepo.server.proxy.OutboundProxyProbe;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.OutboundProxyCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.ProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.support.dao.SecurityDaoAdapter;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class RepositoriesControllerSecurityTest {

  @Test
  void usageRequiresAuthenticationAndUsesAdminReadScope() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("maven-public", RepositoryFormat.MAVEN2));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-admin:maven2:maven-public:read")
            ? AccessDecision.allow() : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);
    var statisticsDao = org.mockito.Mockito.mock(StorageStatisticsDao.class);
    Long id = repositories.repositories.getFirst().id();
    org.mockito.Mockito.when(statisticsDao.repositoryUsage()).thenReturn(Map.of(id,
        new RepositoryUsage(12, 1000, 0),
        999L, new RepositoryUsage(99, 2000, 0)));
    controller.setStorageStatistics(new StorageStatisticsService(statisticsDao));
    assertEquals(Set.of(id), controller.statistics(request("GET", "/internal/repositories/statistics/usage")).usage().keySet());
    assertEquals("12", controller.statistics(request("GET", "/internal/repositories/statistics/usage")).usage().get(id).assetCount());
    org.mockito.Mockito.verify(statisticsDao, org.mockito.Mockito.times(1)).repositoryUsage();
    RepositoriesController denied = controller(repositories, subject("reader"),
        new RecordingSecurityService(permission -> AccessDecision.deny("browse only")));
    denied.setStorageStatistics(new StorageStatisticsService(statisticsDao));
    assertEquals(Map.of(), denied.statistics(request("GET", "/internal/repositories/statistics/usage")).usage());
    RepositoriesController anonymous = controller(repositories, null, security);
    assertThrows(ResponseStatusException.class,
        () -> anonymous.statistics(request("GET", "/internal/repositories/statistics/usage")));
  }

  @Test
  void usageHttpResponsePreservesArbitraryPrecisionMetricsAsDecimalStrings() throws Exception {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("large", RepositoryFormat.MAVEN2));
    RepositoriesController controller = controller(repositories, subject("admin"),
        new RecordingSecurityService(permission -> AccessDecision.allow()));
    var dao = org.mockito.Mockito.mock(StorageStatisticsDao.class);
    Long id = repositories.repositories.getFirst().id();
    org.mockito.Mockito.when(dao.repositoryUsage()).thenReturn(Map.of(id,
        new RepositoryUsage(new BigInteger("9007199254740993"),
            new BigInteger("18446744073709551614"), BigInteger.ZERO)));
    controller.setStorageStatistics(new StorageStatisticsService(dao));
    var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
    var response = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get(
        "/internal/repositories/statistics/usage"))
        .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk())
        .andReturn().getResponse();
    var json = new ObjectMapper().readTree(response.getContentAsString());
    var usage = json.path("usage").path(Long.toString(id));
    assertEquals("9007199254740993", usage.path("assetCount").textValue());
    assertEquals("18446744073709551614", usage.path("totalBytes").textValue());
    assertEquals("0", usage.path("unknownSizeCount").textValue());
    assertEquals(30, json.path("maxAgeSeconds").intValue());
    org.junit.jupiter.api.Assertions.assertFalse(json.path("calculatedAt").isMissingNode());
  }

  @Test
  void renameNeedsEditOnTheRepositoryAndAddOnTheNewName() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("npm-old", RepositoryFormat.NPM));
    String edit = "nexus:repository-admin:npm:npm-old:edit";
    String add = "nexus:repository-admin:npm:npm-new:add";
    var body = new RepositoriesController.RenameRequest("npm-new", null);
    for (Set<String> granted : List.of(Set.<String>of(), Set.of(edit), Set.of(add))) {
      var denied = controller(repositories, subject("editor"), new RecordingSecurityService(permission ->
          granted.contains(permission) ? AccessDecision.allow() : AccessDecision.deny("missing permission")));
      assertThrows(ResponseStatusException.class, () -> denied.rename("npm-old", body, request("POST", "/")));
    }
    assertEquals(null, repositories.renamed);

    var allowed = controller(repositories, subject("editor"), new RecordingSecurityService(permission ->
        Set.of(edit, add).contains(permission) ? AccessDecision.allow() : AccessDecision.deny("missing permission")));
    allowed.rename("npm-old", body, request("POST", "/"));
    assertEquals("npm-old>npm-new:true", repositories.renamed);
    allowed.setTransactionRetry(new com.github.klboke.kkrepo.server.transaction.TransientTransactionRetry(
        org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class), 3, 1));
    allowed.rename("npm-old", new RepositoriesController.RenameRequest("npm-new", false), request("POST", "/"));
    assertEquals("npm-old>npm-new:false", repositories.renamed);
    assertEquals(HttpStatus.CONFLICT, allowed.handleConcurrentChange(
        new org.springframework.dao.CannotAcquireLockException("deadlock")).getStatusCode());

    // Reading aliases is a separate permission from changing them.
    assertThrows(ResponseStatusException.class, () -> allowed.aliases("npm-old", request("GET", "/")));
    allowed.deleteAlias("npm-old", "former", request("DELETE", "/"));
    assertEquals("npm-old/former", repositories.deletedAlias);
  }

  @Test
  void adminListOnlyReturnsRepositoriesWithRepositoryAdminReadPermission() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-public", RepositoryFormat.MAVEN2),
        repo("npm-group", RepositoryFormat.NPM));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-admin:maven2:maven-public:read")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.list("admin", request("GET", "/internal/repositories"));

    assertEquals(List.of("maven-public"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of(
            "nexus:repository-admin:*:*:read",
            "nexus:repository-admin:maven2:maven-public:read",
            "nexus:repository-admin:npm:npm-group:read"),
        security.permissions);
  }

  @Test
  void adminListSkipsPerRepositoryChecksWhenWildcardReadIsAllowed() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-public", RepositoryFormat.MAVEN2),
        repo("npm-group", RepositoryFormat.NPM));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-admin:*:*:read")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("admin"), security);

    List<RepositoryView> visible = controller.list("admin", request("GET", "/internal/repositories"));

    assertEquals(List.of("maven-public", "npm-group"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of("nexus:repository-admin:*:*:read"), security.permissions);
  }

  @Test
  void browseListOnlyReturnsRepositoriesWithBrowsePermission() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-public", RepositoryFormat.MAVEN2),
        repo("npm-group", RepositoryFormat.NPM));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-view:npm:npm-group:browse")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.list(null, request("GET", "/internal/repositories"));

    assertEquals(List.of("npm-group"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of(
            "nexus:repository-view:*:*:browse",
            "nexus:repository-view:maven2:maven-public:browse",
            "nexus:repository-view:npm:npm-group:browse"),
        security.permissions);
  }

  @Test
  void browseListSkipsPerRepositoryChecksWhenWildcardBrowseIsAllowed() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-public", RepositoryFormat.MAVEN2),
        repo("npm-group", RepositoryFormat.NPM));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-view:*:*:browse")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.list(null, request("GET", "/internal/repositories"));

    assertEquals(List.of("maven-public", "npm-group"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of("nexus:repository-view:*:*:browse"), security.permissions);
  }

  @Test
  void uploadableRequiresRepositoryEditPermission() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-releases", RepositoryFormat.MAVEN2),
        repo("npm-hosted", RepositoryFormat.NPM),
        repo("npm-proxy", RepositoryFormat.NPM, RepositoryType.PROXY, true),
        repo("pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED, false));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-view:npm:npm-hosted:edit")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.uploadable(request("GET", "/internal/repositories/uploadable"));

    assertEquals(List.of("npm-hosted"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of(
            "nexus:repository-view:*:*:edit",
            "nexus:repository-view:maven2:maven-releases:edit",
            "nexus:repository-view:npm:npm-hosted:edit"),
        security.permissions);
  }

  @Test
  void uploadableSkipsPerRepositoryChecksWhenWildcardEditIsAllowed() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(
        repo("maven-releases", RepositoryFormat.MAVEN2),
        repo("npm-hosted", RepositoryFormat.NPM),
        repo("npm-proxy", RepositoryFormat.NPM, RepositoryType.PROXY, true),
        repo("pypi-hosted", RepositoryFormat.PYPI, RepositoryType.HOSTED, false));
    RecordingSecurityService security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-view:*:*:edit")
            ? AccessDecision.allow()
            : AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.uploadable(request("GET", "/internal/repositories/uploadable"));

    assertEquals(List.of("maven-releases", "npm-hosted"), visible.stream().map(RepositoryView::name).toList());
    assertEquals(List.of("nexus:repository-view:*:*:edit"), security.permissions);
  }

  @Test
  void uploadableReturnsEmptyWhenRepositoryEditPermissionIsDenied() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("npm-hosted", RepositoryFormat.NPM));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("alice"), security);

    List<RepositoryView> visible = controller.uploadable(request("GET", "/internal/repositories/uploadable"));

    assertEquals(List.of(), visible);
    assertEquals(List.of(
            "nexus:repository-view:*:*:edit",
            "nexus:repository-view:npm:npm-hosted:edit"),
        security.permissions);
  }

  @Test
  void createRequiresRepositoryAdminAddForRecipeFormatAndName() {
    StubRepositoryService repositories = new StubRepositoryService();
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    RepositoriesController controller = controller(repositories, subject("admin"), security);

    controller.create(new CreateCommand("npm-hosted", "npm-hosted", true, "default",
        true, null, null, null, null, null, null), request("POST", "/internal/repositories"));

    assertEquals("nexus:repository-admin:npm:npm-hosted:add", security.permissions.get(0));
    assertEquals("npm-hosted", repositories.created.name());
  }

  @Test
  void updateRequiresRepositoryAdminEditForExistingRepository() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("maven-public", RepositoryFormat.MAVEN2));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.allow());
    RepositoriesController controller = controller(repositories, subject("admin"), security);

    controller.update("maven-public", new UpdateCommand(true, null, null, null, null, null, null, null, null),
        request("PUT", "/internal/repositories/maven-public"));

    assertEquals("nexus:repository-admin:maven2:maven-public:edit", security.permissions.get(0));
    assertEquals("maven-public", repositories.updatedName);
  }

  @Test
  void deleteDoesNotRunWhenRepositoryAdminDeletePermissionIsDenied() {
    StubRepositoryService repositories = new StubRepositoryService();
    repositories.repositories = List.of(repo("maven-public", RepositoryFormat.MAVEN2));
    RecordingSecurityService security = new RecordingSecurityService(permission -> AccessDecision.deny("missing permission"));
    RepositoriesController controller = controller(repositories, subject("admin"), security);

    ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
        () -> controller.delete("maven-public", request("DELETE", "/internal/repositories/maven-public")));

    assertEquals(HttpStatus.FORBIDDEN, thrown.getStatusCode());
    assertEquals("nexus:repository-admin:maven2:maven-public:delete", security.permissions.get(0));
    assertEquals(null, repositories.deletedName);
  }

  @Test
  void scopedAndBatchProxyChangesRequireEditOnEveryRepository() {
    var repositories = mock(RepositoryService.class);
    when(repositories.get("editable")).thenReturn(repo("editable", RepositoryFormat.MAVEN2));
    when(repositories.get("blocked")).thenReturn(repo("blocked", RepositoryFormat.MAVEN2));
    var security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-admin:maven2:editable:edit")
            ? AccessDecision.allow() : AccessDecision.deny("missing permission"));
    var controller = new RepositoriesController(repositories, new StubAuthenticationService(subject("editor")), security);
    var request = request("PUT", "/internal/repositories/outbound-proxy/batch");
    var command = new OutboundProxyCommand(Mode.DIRECT, null, null, null, null, null, false, Mode.OVERRIDE);

    assertEquals(HttpStatus.NO_CONTENT, controller.updateOutboundProxy("editable", command, request).getStatusCode());
    verify(repositories).updateOutboundProxy("editable", command);
    assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
        () -> controller.updateOutboundProxy("blocked", command, request)).getStatusCode());
    verify(repositories, never()).updateOutboundProxy("blocked", command);

    var denied = Map.of("editable", Mode.DIRECT, "blocked", Mode.OVERRIDE);
    assertEquals(HttpStatus.FORBIDDEN, assertThrows(ResponseStatusException.class,
        () -> controller.inheritOutboundProxy(denied, request)).getStatusCode());
    verify(repositories, never()).inheritOutboundProxy(denied);
    var allowed = Map.of("editable", Mode.DIRECT);
    assertEquals(HttpStatus.NO_CONTENT, controller.inheritOutboundProxy(allowed, request).getStatusCode());
    verify(repositories).inheritOutboundProxy(allowed);
    assertThrows(RepositoryValidationException.class, () -> controller.inheritOutboundProxy(Map.of(), request));
    assertThrows(RepositoryValidationException.class,
        () -> controller.inheritOutboundProxy(java.util.Collections.singletonMap("editable", null), request));
  }

  @Test
  void proxyProbeUsesOnlyConfiguredEligibleUpstreamAndRequiresRepositoryRead() {
    var repositories = mock(RepositoryService.class);
    var probe = mock(OutboundProxyProbe.class);
    var repository = mock(RepositoryView.class);
    when(repository.format()).thenReturn(RepositoryFormat.MAVEN2);
    when(repositories.get("upstream")).thenReturn(repository);
    var security = new RecordingSecurityService(permission ->
        permission.equals("nexus:repository-admin:maven2:upstream:read")
            ? AccessDecision.allow() : AccessDecision.deny("missing permission"));
    var controller = new RepositoriesController(repositories, new StubAuthenticationService(subject("operator")), security);
    controller.setOutboundProxyProbe(probe);
    var request = request("POST", "/internal/repositories/upstream/outbound-proxy/test");
    var command = new OutboundProxySettings.Command(1L, true, "HTTP", "proxy.example.org", 3128,
        null, null, false, List.of());
    assertThrows(RepositoryValidationException.class, () -> controller.testOutboundProxy("upstream", command, request));

    var proxy = mock(ProxySettings.class);
    when(repository.proxy()).thenReturn(proxy);
    when(proxy.allowedRedirectHosts()).thenReturn(List.of("*"), List.of());
    when(proxy.remoteUrl()).thenReturn("https://upstream.example.org");
    var reached = new OutboundProxyProbe.Result("UPSTREAM_REACHED", 200, true);
    when(probe.test("https://upstream.example.org", command)).thenReturn(reached);
    assertThrows(RepositoryValidationException.class, () -> controller.testOutboundProxy("upstream", command, request));
    when(proxy.blockOutboundConnections()).thenReturn(true);
    assertThrows(RepositoryValidationException.class, () -> controller.testOutboundProxy("upstream", command, request));
    when(proxy.blockOutboundConnections()).thenReturn(false);
    assertEquals(reached, controller.testOutboundProxy("upstream", command, request));
    verify(probe).test("https://upstream.example.org", command);
    assertEquals(List.of("nexus:repository-admin:maven2:upstream:read",
        "nexus:repository-admin:maven2:upstream:read",
        "nexus:repository-admin:maven2:upstream:read", "nexus:repository-admin:maven2:upstream:read"),
        security.permissions);
  }

  @Test
  void unauthenticatedRepositoryManagementRequestsAreRejected() {
    RepositoriesController controller = controller(
        new StubRepositoryService(),
        null,
        new RecordingSecurityService(permission -> AccessDecision.allow()));

    ResponseStatusException thrown = assertThrows(ResponseStatusException.class,
        () -> controller.recipes(request("GET", "/internal/repositories/recipes")));

    assertEquals(HttpStatus.UNAUTHORIZED, thrown.getStatusCode());
  }

  private static RepositoriesController controller(
      StubRepositoryService repositories,
      AuthenticatedSubject subject,
      RecordingSecurityService security) {
    return new RepositoriesController(
        repositories,
        new StubAuthenticationService(subject),
        security);
  }

  private static RepositoryView repo(String name, RepositoryFormat format) {
    return repo(name, format, RepositoryType.HOSTED, true);
  }

  private static RepositoryView repo(String name, RepositoryFormat format, RepositoryType type, boolean online) {
    String recipe = RepositoryRecipes.list().stream()
        .filter(candidate -> candidate.format() == format)
        .filter(candidate -> candidate.type() == type)
        .findFirst()
        .map(RepositoryRecipe::name)
        .orElse(format.name().toLowerCase(java.util.Locale.ROOT) + "-hosted");
    return new RepositoryView(
        1L,
        name,
        recipe,
        format,
        type,
        online,
        "default",
        true,
        "/repository/" + name + "/",
        null,
        null,
        null,
        null,
        null,
        null);
  }

  private static AuthenticatedSubject subject(String userId) {
    return new AuthenticatedSubject(
        "Local",
        userId,
        "local",
        null,
        new PermissionSubject("Local", userId, Set.of(), null));
  }

  private static HttpServletRequest request(String method, String uri) {
    Map<String, Object> attributes = new LinkedHashMap<>();
    return (HttpServletRequest) Proxy.newProxyInstance(
        RepositoriesControllerSecurityTest.class.getClassLoader(),
        new Class<?>[] {HttpServletRequest.class},
        (proxy, invoked, args) -> switch (invoked.getName()) {
          case "getMethod" -> method;
          case "getRequestURI" -> uri;
          case "getContextPath" -> "";
          case "getDispatcherType" -> DispatcherType.REQUEST;
          case "getAttribute" -> attributes.get(String.valueOf(args[0]));
          case "setAttribute" -> {
            attributes.put(String.valueOf(args[0]), args[1]);
            yield null;
          }
          case "removeAttribute" -> {
            attributes.remove(String.valueOf(args[0]));
            yield null;
          }
          case "toString" -> method + " " + uri;
          default -> primitiveDefault(invoked.getReturnType());
        });
  }

  private static Object primitiveDefault(Class<?> type) {
    if (boolean.class.equals(type)) {
      return false;
    }
    if (int.class.equals(type) || long.class.equals(type) || short.class.equals(type) || byte.class.equals(type)) {
      return 0;
    }
    if (char.class.equals(type)) {
      return '\0';
    }
    return null;
  }

  private static class StubAuthenticationService extends SecurityAuthenticationService {
    private final AuthenticatedSubject subject;

    private StubAuthenticationService(AuthenticatedSubject subject) {
      super(new SecurityDaoAdapter(null, null), new ObjectMapper(), "X-Nexus-Plus-Token");
      this.subject = subject;
    }

    @Override
    public Optional<AuthenticatedSubject> authenticate(HttpServletRequest request) {
      return Optional.ofNullable(subject);
    }

    @Override
    public Optional<AuthenticatedSubject> authenticateAnonymous(HttpServletRequest request) {
      return Optional.empty();
    }
  }

  private static class RecordingSecurityService extends SecurityManagementService {
    private final Function<String, AccessDecision> decisions;
    private final List<String> permissions = new ArrayList<>();

    private RecordingSecurityService(Function<String, AccessDecision> decisions) {
      super(new SecurityDaoAdapter(null, null));
      this.decisions = decisions;
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, String requestedPermission) {
      permissions.add(requestedPermission);
      return decisions.apply(requestedPermission);
    }

    @Override
    public AccessDecision decide(PermissionSubject subject, RepositoryPermission permission) {
      String requestedPermission = repositoryPermissionString(permission);
      permissions.add(requestedPermission);
      return decisions.apply(requestedPermission);
    }

    private static String repositoryPermissionString(RepositoryPermission permission) {
      String format;
      if (permission.format() == null) {
        format = "*";
      } else {
        format = permission.format().name().toLowerCase(java.util.Locale.ROOT);
      }
      String repository = permission.repository() == null || permission.repository().isBlank()
          ? "*"
          : permission.repository();
      String action = permission.action() == null ? "read" : permission.action().nexusAction();
      return "nexus:repository-view:" + format + ":" + repository + ":" + action;
    }
  }

  private static class StubRepositoryService extends RepositoryService {
    private List<RepositoryView> repositories = List.of();
    private CreateCommand created;
    private String updatedName;
    private String deletedName;
    private String renamed;
    private String deletedAlias;

    @Override
    public RepositoryView rename(String name, String newName, boolean keepAlias) {
      renamed = name + ">" + newName + ":" + keepAlias;
      return get(name);
    }

    @Override
    public void deleteAlias(String name, String alias) {
      deletedAlias = name + "/" + alias;
    }

    private StubRepositoryService() {
      super(null, null, null, null, "/repository");
    }

    @Override
    public List<RepositoryView> list() {
      return repositories;
    }

    @Override
    public RepositoryView get(String name) {
      return repositories.stream()
          .filter(repository -> repository.name().equals(name))
          .findFirst()
          .orElseThrow(() -> new RepositoryNotFoundException(name));
    }

    @Override
    public RepositoryView create(CreateCommand command) {
      created = command;
      return repo(command.name(), RepositoryRecipes.byName(command.recipe()).map(RepositoryRecipe::format).orElse(RepositoryFormat.NPM));
    }

    @Override
    public RepositoryView update(String name, UpdateCommand command) {
      updatedName = name;
      return get(name);
    }

    @Override
    public void delete(String name) {
      deletedName = name;
    }

    @Override
    public RepositoryView replaceMembers(String name, List<String> memberNames) {
      updatedName = name;
      return get(name);
    }

    @Override
    public List<RepositoryRecipe> recipes() {
      return RepositoryRecipes.list();
    }
  }
}
