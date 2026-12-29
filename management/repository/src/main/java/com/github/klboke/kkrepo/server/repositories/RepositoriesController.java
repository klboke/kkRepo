package com.github.klboke.kkrepo.server.repositories;

import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryAttributes.ConanOverrides;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipe;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.arch.ArchService;
import com.github.klboke.kkrepo.server.arch.ArchSigningService;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.catalog.RepositoryView;
import com.github.klboke.kkrepo.server.conan.ConanManifestPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.runtime.RepositoryValidationException;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxyConfig.Mode;
import com.github.klboke.kkrepo.server.proxy.OutboundProxyProbe;
import com.github.klboke.kkrepo.server.runtime.proxy.OutboundProxySettings;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.OutboundProxyCommand;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.CreateCommand;
import com.github.klboke.kkrepo.server.catalog.RepositoryCommands.UpdateCommand;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService;
import com.github.klboke.kkrepo.server.statistics.StorageStatisticsService.UsageSnapshot;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse;
import com.github.klboke.kkrepo.server.statistics.StorageUsageResponse.RepositoryUsage;
import jakarta.servlet.http.HttpServletRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.io.IOException;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/internal/repositories")
@RegisterReflectionForBinding({
    RepositoriesController.MembersRequest.class,
    RepositoriesController.AptRebuildRequest.class,
    RepositoriesController.AptSigningKeyRequest.class,
    RepositoriesController.AlpineRebuildRequest.class,
    RepositoriesController.AlpineSigningKeyRequest.class
})
public class RepositoriesController {
  private final RepositoryService service;
  private final SecurityAuthenticationService authenticationService;
  private final SecurityManagementService securityService;
  private AptService aptService;
  private AlpineService alpineService;
  private ArchService archService;
  private RService rService;
  private ConanRegistryDao conanRegistry;
  private ConanManifestPolicy conanManifestPolicy;
  private RepositoryRuntimeRegistry runtimeRegistry;
  private StorageStatisticsService statistics;

  public RepositoriesController(
      RepositoryService service,
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService) {
    this.service = service;
    this.authenticationService = authenticationService;
    this.securityService = securityService;
  }

  @Autowired
  void setStorageStatistics(StorageStatisticsService statistics) {
    this.statistics = statistics;
  }

  @GetMapping("/statistics/usage")
  public UsageSnapshot<RepositoryUsage> statistics(
      HttpServletRequest request) {
    requireAuthenticated(request);
    return StorageUsageResponse.assets(
        statistics.assets(list("admin", request).stream().map(RepositoryView::id).toList()));
  }

  @Autowired(required = false)
  void setAptManagement(
      AptService aptService, RepositoryRuntimeRegistry runtimeRegistry) {
    this.aptService = aptService;
    this.runtimeRegistry = runtimeRegistry;
  }

  @Autowired(required = false)
  void setAlpineManagement(
      AlpineService alpineService, RepositoryRuntimeRegistry runtimeRegistry) {
    this.alpineService = alpineService;
    this.runtimeRegistry = runtimeRegistry;
  }

  @Autowired(required = false)
  void setArchManagement(
      ArchService archService, RepositoryRuntimeRegistry runtimeRegistry) {
    this.archService = archService;
    this.runtimeRegistry = runtimeRegistry;
  }

  @Autowired(required = false)
  void setRManagement(RService rService, RepositoryRuntimeRegistry runtimeRegistry) {
    this.rService = rService;
    this.runtimeRegistry = runtimeRegistry;
  }

  @Autowired(required = false)
  void setConanManagement(ConanRegistryDao conanRegistry) {
    this.conanRegistry = conanRegistry;
  }

  @GetMapping
  public List<RepositoryView> list(
      @RequestParam(name = "purpose", required = false) String purpose,
      HttpServletRequest request) {
    AuthenticatedSubject subject = currentOrAnonymous(request).orElse(null);
    if (subject == null) {
      return List.of();
    }
    boolean adminPurpose = "admin".equalsIgnoreCase(purpose);
    List<RepositoryView> repositories = service.list();
    if (adminPurpose) {
      if (allRepositoryAdminAllowed(subject, "read")) {
        return repositories;
      }
      return repositories.stream()
          .filter(repository -> repositoryAdminAllowed(subject, repository.format(), repository.name(), "read"))
          .toList();
    }
    if (allRepositoryActionAllowed(subject, PermissionAction.BROWSE)) {
      return repositories;
    }
    return repositories.stream()
        .filter(repository -> repositoryBrowseAllowed(subject, repository))
        .toList();
  }

  @GetMapping("/uploadable")
  public List<RepositoryView> uploadable(HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    List<RepositoryView> candidates = service.list().stream()
        .filter(repository -> repository.online() && repository.type() == RepositoryType.HOSTED
            && repository.format() != RepositoryFormat.GITLFS)
        .toList();
    if (allRepositoryActionAllowed(subject, PermissionAction.EDIT)) {
      return candidates;
    }
    return candidates.stream()
        .filter(repository -> repositoryActionAllowed(subject, repository, PermissionAction.EDIT))
        .toList();
  }

  @Autowired
  void setConanManifestPolicy(ConanManifestPolicy policy) {
    this.conanManifestPolicy = policy;
  }

  @GetMapping("/conan/defaults")
  public ConanOverrides conanDefaults(HttpServletRequest request) {
    // Like recipes, these non-secret defaults are needed before a repository exists.
    requireAuthenticated(request);
    return conanManifestPolicy.defaults();
  }

  @GetMapping("/recipes")
  public List<RepositoryRecipe> recipes(HttpServletRequest request) {
    requireAuthenticated(request);
    return service.recipes();
  }

  @GetMapping("/{name}")
  public RepositoryView get(@PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView view = service.get(name);
    requireRepositoryAdmin(subject, view.format(), view.name(), "read");
    return view;
  }

  @PostMapping
  public ResponseEntity<RepositoryView> create(
      @RequestBody CreateCommand command,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    requireRepositoryAdmin(subject, formatForCreate(command), command == null ? null : command.name(), "add");
    RepositoryView view = service.create(command);
    return ResponseEntity.status(HttpStatus.CREATED).body(view);
  }

  @PutMapping("/{name}")
  public RepositoryView update(
      @PathVariable("name") String name,
      @RequestBody UpdateCommand command,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = service.get(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    return service.update(name, command);
  }

  @DeleteMapping("/{name}")
  public ResponseEntity<Void> delete(@PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = service.get(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "delete");
    service.delete(name);
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/{name}/members")
  public RepositoryView replaceMembers(
      @PathVariable("name") String name,
      @RequestBody MembersRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = service.get(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    return service.replaceMembers(name, body.memberNames());
  }

  private OutboundProxyProbe outboundProxyProbe;

  @Autowired
  void setOutboundProxyProbe(OutboundProxyProbe probe) {
    this.outboundProxyProbe = probe;
  }

  @PutMapping("/{name}/outbound-proxy")
  public ResponseEntity<Void> updateOutboundProxy(
      @PathVariable("name") String name, @RequestBody OutboundProxyCommand command,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView repository = service.get(name);
    requireRepositoryAdmin(subject, repository.format(), name, "edit");
    service.updateOutboundProxy(name, command);
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/outbound-proxy/batch")
  public ResponseEntity<Void> inheritOutboundProxy(
      @RequestBody Map<String, Mode> modes, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    if (modes.isEmpty() || modes.size() > 500 || modes.values().stream().anyMatch(Objects::isNull)) {
      throw new RepositoryValidationException("Select up to 500 repositories with their current proxy modes");
    }
    for (String name : modes.keySet()) {
      RepositoryView repository = service.get(name);
      requireRepositoryAdmin(subject, repository.format(), name, "edit");
    }
    service.inheritOutboundProxy(modes);
    return ResponseEntity.noContent().build();
  }

  @PostMapping("/{name}/outbound-proxy/test")
  public OutboundProxyProbe.Result testOutboundProxy(
      @PathVariable("name") String name, @RequestBody OutboundProxySettings.Command command,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView repository = service.get(name);
    requireRepositoryAdmin(subject, repository.format(), name, "read");
    if (repository.proxy() == null || repository.proxy().allowedRedirectHosts().contains("*")) {
      throw new RepositoryValidationException("Select a proxy repository that can use the system proxy");
    }
    if (Boolean.TRUE.equals(repository.proxy().blockOutboundConnections())) {
      throw new RepositoryValidationException("Outbound connections are blocked for this repository");
    }
    return outboundProxyProbe.test(repository.proxy().remoteUrl(), command);
  }

  @GetMapping("/{name}/apt/status")
  public AptService.Status aptStatus(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAptRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    return apt().status(aptRuntime(name));
  }

  @GetMapping("/{name}/conan/status")
  public ConanRegistryDao.RepositoryStatus conanStatus(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = service.get(name);
    if (existing.format() != RepositoryFormat.CONAN) {
      throw new RepositoryValidationException("Repository is not a Conan repository");
    }
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    if (conanRegistry == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Conan repository service is unavailable");
    }
    return conanRegistry.status(existing.id());
  }

  @PostMapping("/{name}/apt/rebuild")
  public ResponseEntity<Void> rebuildApt(
      @PathVariable("name") String name,
      @RequestBody(required = false) AptRebuildRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAptRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    apt().rebuild(aptRuntime(name), body == null ? null : body.distribution());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/{name}/apt/signing-key")
  public AptService.KeyStatus rotateAptSigningKey(
      @PathVariable("name") String name,
      @RequestBody AptSigningKeyRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAptRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    if (body == null) {
      throw new RepositoryValidationException("APT signing key request is required");
    }
    boolean generate = Boolean.TRUE.equals(body.generate());
    if (!generate && (body.privateKey() == null || body.privateKey().isBlank())) {
      throw new RepositoryValidationException(
          "APT private signing key is required unless generate is true");
    }
    if (generate && body.privateKey() != null && !body.privateKey().isBlank()) {
      throw new RepositoryValidationException(
          "APT signing key request cannot import and generate a key at the same time");
    }
    var row = generate
        ? apt().rotateGeneratedKey(aptRuntime(name))
        : apt().rotateKey(aptRuntime(name), body.privateKey(), body.passphrase());
    return new AptService.KeyStatus(
        row.revision(), row.keyId(), row.fingerprint(), row.createdAt());
  }

  @GetMapping("/{name}/alpine/status")
  public AlpineService.Status alpineStatus(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAlpineRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    return alpine().status(alpineRuntime(name));
  }

  @PostMapping("/{name}/alpine/rebuild")
  public ResponseEntity<Void> rebuildAlpine(
      @PathVariable("name") String name,
      @RequestBody AlpineRebuildRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAlpineRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    if (body == null || body.namespace() == null || body.namespace().isBlank()) {
      throw new RepositoryValidationException("Alpine namespace is required");
    }
    alpine().rebuild(alpineRuntime(name), body.namespace());
    return ResponseEntity.noContent().build();
  }

  @PutMapping("/{name}/alpine/signing-key")
  public AlpineService.KeyStatus rotateAlpineSigningKey(
      @PathVariable("name") String name,
      @RequestBody AlpineSigningKeyRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAlpineRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    if (body == null) {
      throw new RepositoryValidationException("Alpine signing key request is required");
    }
    boolean generate = Boolean.TRUE.equals(body.generate());
    boolean importing = body.privateKey() != null && !body.privateKey().isBlank();
    if (generate == importing) {
      throw new RepositoryValidationException(
          "Provide exactly one of generate=true or an Alpine private key");
    }
    var row = generate
        ? alpine().rotateGeneratedKey(alpineRuntime(name))
        : alpine().rotateKey(
            alpineRuntime(name), body.privateKey(), body.keyFilename(), body.signatureType());
    return new AlpineService.KeyStatus(
        row.revision(), row.keyFilename(), row.fingerprint(), row.signatureType(), row.createdAt());
  }

  @GetMapping("/{name}/arch/status")
  public Map<String, Object> archStatus(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireArchRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    ArchSigningService.KeyStatus status = arch().keyStatus(archRuntime(name));
    // Always return an explicit JSON object: serializing the null status produced an empty 200
    // body that broke clients parsing JSON for normal unsigned repositories.
    if (status == null) {
      return Map.of("configured", false);
    }
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("configured", true);
    body.put("revision", status.revision());
    body.put("keyId", status.keyId());
    body.put("fingerprint", status.fingerprint());
    body.put("createdAt", status.createdAt() == null ? null : status.createdAt().toString());
    return body;
  }

  @PutMapping("/{name}/arch/signing-key")
  public ArchSigningService.KeyStatus rotateArchSigningKey(
      @PathVariable("name") String name,
      @RequestBody ArchSigningKeyRequest body,
      HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireArchRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    if (body == null) {
      throw new RepositoryValidationException("Arch signing key request is required");
    }
    boolean generate = Boolean.TRUE.equals(body.generate());
    boolean importing = body.privateKey() != null && !body.privateKey().isBlank();
    if (generate == importing) {
      throw new RepositoryValidationException(
          "Provide exactly one of generate=true or an Arch private key");
    }
    if (generate) {
      return arch().rotateGeneratedKey(archRuntime(name));
    }
    try {
      return arch().rotateKey(archRuntime(name), body.privateKey(), body.passphrase());
    } catch (IllegalArgumentException unusable) {
      // The signing service only reports what is wrong with the key, never its content.
      throw new RepositoryValidationException(unusable.getMessage());
    }
  }

  @GetMapping("/{name}/arch/public-key")
  public ResponseEntity<byte[]> archPublicKey(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireArchRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    var response = arch().publicKey(archRuntime(name), false);
    try (var input = response.body()) {
      ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status())
          .contentLength(response.contentLength());
      if (response.contentType() != null) {
        builder.header("Content-Type", response.contentType());
      }
      byte[] bytes = input == null ? new byte[0] : input.readAllBytes();
      return builder.body(bytes);
    } catch (java.io.IOException error) {
      throw new ResponseStatusException(
          HttpStatus.INTERNAL_SERVER_ERROR, "Unable to read Arch public key", error);
    }
  }

  @GetMapping("/{name}/alpine/public-key")
  public ResponseEntity<byte[]> alpinePublicKey(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireAlpineRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    var response = alpine().publicKey(alpineRuntime(name), false);
    try (var input = response.body()) {
      ResponseEntity.BodyBuilder builder = ResponseEntity.status(response.status())
          .contentLength(response.contentLength());
      if (response.contentType() != null) {
        builder.header("Content-Type", response.contentType());
      }
      response.headers().forEach(builder::header);
      return builder.body(input == null ? new byte[0] : input.readAllBytes());
    } catch (IOException error) {
      throw new ResponseStatusException(
          HttpStatus.INTERNAL_SERVER_ERROR, "Unable to read Alpine public key", error);
    }
  }

  @GetMapping("/{name}/r/status")
  public RService.Status rStatus(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireRRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "read");
    return r().status(repositoryRuntime(name));
  }

  @PostMapping("/{name}/r/rebuild")
  public ResponseEntity<Void> rebuildR(
      @PathVariable("name") String name, HttpServletRequest request) {
    AuthenticatedSubject subject = requireAuthenticated(request);
    RepositoryView existing = requireRRepository(name);
    requireRepositoryAdmin(subject, existing.format(), existing.name(), "edit");
    r().rebuild(repositoryRuntime(name));
    return ResponseEntity.noContent().build();
  }

  @ExceptionHandler(RepositoryNotFoundException.class)
  public ResponseEntity<Map<String, String>> handleNotFound(RepositoryNotFoundException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
  }

  @ExceptionHandler(RepositoryExceptions.NotFoundException.class)
  public ResponseEntity<Map<String, String>> handleMissingContent(
      RepositoryExceptions.NotFoundException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
  }

  @ExceptionHandler(org.springframework.dao.DuplicateKeyException.class)
  public ResponseEntity<Map<String, String>> handleConflict(org.springframework.dao.DuplicateKeyException e) {
    return ResponseEntity.status(HttpStatus.CONFLICT)
        .body(Map.of("message", "Repository name or Docker connector port is already in use"));
  }

  @ExceptionHandler(RepositoryValidationException.class)
  public ResponseEntity<Map<String, String>> handleValidation(RepositoryValidationException e) {
    return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(Map.of("message", e.getMessage()));
  }

  public record MembersRequest(List<String> memberNames) {
  }

  public record AptRebuildRequest(String distribution) {
  }

  public record AptSigningKeyRequest(String privateKey, String passphrase, Boolean generate) {
  }

  public record AlpineRebuildRequest(String namespace) {
  }

  public record AlpineSigningKeyRequest(
      String privateKey, String keyFilename, String signatureType, Boolean generate) {
  }

  public record ArchSigningKeyRequest(String privateKey, String passphrase, Boolean generate) {
  }

  private RepositoryView requireAptRepository(String name) {
    RepositoryView view = service.get(name);
    if (view.format() != RepositoryFormat.APT || view.type() == RepositoryType.GROUP) {
      throw new RepositoryValidationException("Repository is not an APT hosted/proxy repository");
    }
    return view;
  }

  private RepositoryView requireAlpineRepository(String name) {
    RepositoryView view = service.get(name);
    if (view.format() != RepositoryFormat.ALPINE) {
      throw new RepositoryValidationException("Repository is not an Alpine repository");
    }
    return view;
  }

  private RepositoryView requireArchRepository(String name) {
    RepositoryView view = service.get(name);
    if (view.format() != RepositoryFormat.ARCH) {
      throw new RepositoryValidationException("Repository is not an Arch Linux repository");
    }
    if (view.type() == RepositoryType.PROXY) {
      throw new RepositoryValidationException(
          "Arch proxy repositories pass through upstream signatures; use a hosted or group repository");
    }
    return view;
  }

  private RepositoryView requireRRepository(String name) {
    RepositoryView view = service.get(name);
    if (view.format() != RepositoryFormat.R) {
      throw new RepositoryValidationException("Repository is not an R repository");
    }
    return view;
  }

  private AptService apt() {
    if (aptService == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "APT repository service is unavailable");
    }
    return aptService;
  }

  private AlpineService alpine() {
    if (alpineService == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Alpine repository service is unavailable");
    }
    return alpineService;
  }

  private RService r() {
    if (rService == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "R repository service is unavailable");
    }
    return rService;
  }

  private RepositoryRuntime repositoryRuntime(String name) {
    if (runtimeRegistry == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Repository runtime registry is unavailable");
    }
    return runtimeRegistry.resolve(name)
        .orElseThrow(() -> new RepositoryNotFoundException("Repository not found: " + name));
  }

  private RepositoryRuntime aptRuntime(String name) {
    if (runtimeRegistry == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Repository runtime registry is unavailable");
    }
    return runtimeRegistry.resolve(name)
        .orElseThrow(() -> new RepositoryNotFoundException("Repository not found: " + name));
  }

  private ArchService arch() {
    if (archService == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Arch Linux repository service is unavailable");
    }
    return archService;
  }

  private RepositoryRuntime archRuntime(String name) {
    if (runtimeRegistry == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Repository runtime registry is unavailable");
    }
    return runtimeRegistry.resolve(name)
        .orElseThrow(() -> new RepositoryNotFoundException("Repository not found: " + name));
  }

  private RepositoryRuntime alpineRuntime(String name) {
    if (runtimeRegistry == null) {
      throw new ResponseStatusException(
          HttpStatus.SERVICE_UNAVAILABLE, "Repository runtime registry is unavailable");
    }
    return runtimeRegistry.resolve(name)
        .orElseThrow(() -> new RepositoryNotFoundException("Repository not found: " + name));
  }

  private AuthenticatedSubject requireAuthenticated(HttpServletRequest request) {
    Optional<AuthenticatedSubject> authenticated = currentSubject(request)
        .or(() -> authenticationService.authenticate(request));
    if (authenticated.isEmpty()) {
      throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required");
    }
    request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, authenticated.get());
    return authenticated.get();
  }

  private Optional<AuthenticatedSubject> currentOrAnonymous(HttpServletRequest request) {
    Optional<AuthenticatedSubject> authenticated = currentSubject(request)
        .or(() -> authenticationService.authenticate(request));
    if (authenticated.isPresent()) {
      request.setAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE, authenticated.get());
      return authenticated;
    }
    return authenticationService.hasPresentedCredentials(request)
        ? Optional.empty() : authenticationService.authenticateAnonymous(request);
  }

  private Optional<AuthenticatedSubject> currentSubject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject instanceof AuthenticatedSubject authenticated
        && authenticated.userId() != null
        && !authenticated.userId().isBlank()) {
      return Optional.of(authenticated);
    }
    return Optional.empty();
  }

  private void requireRepositoryAdmin(
      AuthenticatedSubject subject,
      RepositoryFormat format,
      String repository,
      String action) {
    AccessDecision decision = repositoryAdminDecision(subject, format, repository, action);
    if (!decision.allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, decision.reason());
    }
  }

  private boolean repositoryAdminAllowed(
      AuthenticatedSubject subject,
      RepositoryFormat format,
      String repository,
      String action) {
    return repositoryAdminDecision(subject, format, repository, action).allowed();
  }

  private boolean repositoryBrowseAllowed(AuthenticatedSubject subject, RepositoryView repository) {
    return repositoryActionAllowed(subject, repository, PermissionAction.BROWSE);
  }

  private boolean allRepositoryAdminAllowed(AuthenticatedSubject subject, String action) {
    return repositoryAdminDecision(subject, null, null, action).allowed();
  }

  private boolean allRepositoryActionAllowed(AuthenticatedSubject subject, PermissionAction action) {
    String permission = "nexus:repository-view:*:*:" + action.nexusAction();
    return securityService.decide(subject.permissionSubject(), permission).allowed();
  }

  private boolean repositoryActionAllowed(
      AuthenticatedSubject subject,
      RepositoryView repository,
      PermissionAction action) {
    return securityService.decide(
        subject.permissionSubject(),
        new RepositoryPermission(repository.name(), repository.format(), "", action)).allowed();
  }

  private boolean applicationPermissionAllowed(AuthenticatedSubject subject, String permission) {
    return securityService.decide(subject.permissionSubject(), permission).allowed();
  }

  private AccessDecision repositoryAdminDecision(
      AuthenticatedSubject subject,
      RepositoryFormat format,
      String repository,
      String action) {
    return securityService.decide(subject.permissionSubject(),
        NexusRepositorySecurityContributor.adminPermission(format, repository, action));
  }

  private static RepositoryFormat formatForCreate(CreateCommand command) {
    if (command == null) {
      return null;
    }
    return RepositoryRecipes.byName(command.recipe())
        .map(RepositoryRecipe::format)
        .orElse(null);
  }
}
