package com.github.klboke.kkrepo.server.browse;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.github.klboke.kkrepo.server.catalog.BrowseAssetVisibility;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.auth.AccessDecision;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.AssetDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.BrowseNodeDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.ConanRegistryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.ansible.AnsibleGalaxyPathParser;
import com.github.klboke.kkrepo.protocol.conan.ConanPaths;
import com.github.klboke.kkrepo.protocol.conan.ConanReference;
import com.github.klboke.kkrepo.server.conda.CondaBrowsePaths;
import com.github.klboke.kkrepo.server.ohpm.OhpmBrowseService;
import com.github.klboke.kkrepo.server.catalog.RepositoryNotFoundException;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityAuthenticationService;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.aot.hint.annotation.RegisterReflectionForBinding;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Read-only browse API backing the /browse UI. Returns one level of the browse_node tree per
 * call so the UI can render directories incrementally without loading the whole repository.
 */
@RegisterReflectionForBinding({
    BrowseController.BrowseListing.class,
    BrowseController.BrowseEntry.class,
    BrowseAssetDetailService.BrowseAssetDetail.class
})
@RestController
@RequestMapping("/internal/browse")
public class BrowseController {
  private final RepositoryDao repositoryDao;
  private final BrowseNodeDao browseNodeDao;
  private final DockerBrowseService dockerBrowseService;
  private final TerraformBrowseService terraformBrowseService;
  private final SwiftBrowseService swiftBrowseService;
  private final BrowseAssetDetailService assetDetailService;
  private final SecurityAuthenticationService authenticationService;
  private final SecurityManagementService securityService;
  private AssetDao assetDao;
  private ConanRegistryDao conanDao;
  private OhpmBrowseService ohpmBrowse;
  private RHostedBrowseIndexes rIndexes;
  private WingetBrowseService winget;

  @Autowired
  void setWingetBrowseService(WingetBrowseService winget) {
    this.winget = winget;
  }

  @Autowired
  void setRHostedBrowseIndexes(RHostedBrowseIndexes rIndexes) {
    this.rIndexes = rIndexes;
  }

  @Autowired
  void setOhpmBrowseService(OhpmBrowseService ohpmBrowse) {
    this.ohpmBrowse = ohpmBrowse;
  }

  @Autowired
  public BrowseController(
      RepositoryDao repositoryDao,
      BrowseNodeDao browseNodeDao,
      DockerBrowseService dockerBrowseService,
      TerraformBrowseService terraformBrowseService,
      SwiftBrowseService swiftBrowseService,
      BrowseAssetDetailService assetDetailService,
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService) {
    this.repositoryDao = repositoryDao;
    this.browseNodeDao = browseNodeDao;
    this.dockerBrowseService = dockerBrowseService;
    this.terraformBrowseService = terraformBrowseService;
    this.swiftBrowseService = swiftBrowseService;
    this.assetDetailService = assetDetailService;
    this.authenticationService = authenticationService;
    this.securityService = securityService;
  }

  @Autowired(required = false)
  void setAssetDao(AssetDao assetDao) {
    this.assetDao = assetDao;
  }

  @Autowired(required = false)
  void setConanRegistryDao(ConanRegistryDao conanDao) {
    this.conanDao = conanDao;
  }

  public BrowseController(
      RepositoryDao repositoryDao,
      BrowseNodeDao browseNodeDao,
      DockerBrowseService dockerBrowseService,
      BrowseAssetDetailService assetDetailService,
      SecurityAuthenticationService authenticationService,
      SecurityManagementService securityService) {
    this(
        repositoryDao,
        browseNodeDao,
        dockerBrowseService,
        null,
        null,
        assetDetailService,
        authenticationService,
        securityService);
  }

  @GetMapping("/{repository}")
  public BrowseListing list(
      @PathVariable("repository") String repository,
      @RequestParam(value = "path", required = false) String path,
      @RequestParam(value = "source", required = false) String sourceRepository,
      HttpServletRequest request) {
    RepositoryRecord repo = repositoryDao.findByName(repository)
        .orElseThrow(() -> new RepositoryNotFoundException(repository));
    String parent = normalize(path);
    AuthenticatedSubject subject = currentOrAnonymous(request).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"));
    requireBrowse(subject, repo, parent);
    rejectHiddenPath(repo.format(), parent);
    if (repo.format() == RepositoryFormat.WINGET) {
      if (!parent.isEmpty() || (sourceRepository != null && !sourceRepository.equals(repository))) {
        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
      }
      return winget.list(repo, subject, request.getParameter("q"), request.getParameter("continuationToken"));
    }
    // For GROUP repos browse_node has nothing of its own — fan out across members and merge.
    // The first member that surfaces a given path wins (matches Maven group "first-win" rules).
    List<RepositoryRecord> sources = BrowseRepositorySources.sources(repo, repositoryDao);
    sources = selectSources(repo, sources, sourceRepository);
    if (repo.format() == RepositoryFormat.DOCKER && dockerBrowseService != null) {
      return new BrowseListing(repo.name(), parent, dockerBrowseService.list(repo, sources, parent));
    }
    if (repo.format() == RepositoryFormat.TERRAFORM && terraformBrowseService != null) {
      Optional<List<BrowseEntry>> projected = terraformBrowseService.list(repo, sources, parent);
      if (projected.isPresent()) {
        return new BrowseListing(repo.name(), parent, sorted(repo.format(), projected.orElseThrow()));
      }
    }
    if (repo.format() == RepositoryFormat.SWIFT && swiftBrowseService != null) {
      Optional<List<BrowseEntry>> projected = swiftBrowseService.list(repo, sources, parent);
      if (projected.isPresent()) {
        return new BrowseListing(repo.name(), parent, sorted(repo.format(), projected.orElseThrow()));
      }
    }
    BrowsePath browsePath = browsePath(repo.format(), parent);
    LinkedHashMap<String, BrowseEntry> merged = new LinkedHashMap<>();
    for (RepositoryRecord source : sources) {
      for (BrowseNodeDao.BrowseChild row : browseNodeDao.listChildren(source.id(), browsePath.storageParent())) {
        if (!row.hasAssetSubtree() || BrowseAssetVisibility.hidden(repo.format(), row.path())) {
          continue;
        }
        if (isNpmInternalTarballDirectory(repo, browsePath.storageParent(), row)) {
          for (BrowseNodeDao.BrowseChild tarball : browseNodeDao.listChildren(source.id(), row.path())) {
            // Scoped and custom tarball suffixes may contain directories. Hide only the
            // protocol's dash level, retaining navigable subtrees and their canonical paths.
            if (tarball.hasAssetSubtree() && !BrowseAssetVisibility.hidden(repo.format(), tarball.path())) {
              mergeEntry(merged, toEntry(repo, source, tarball, browsePath));
            }
          }
        } else {
          mergeEntry(merged, toEntry(repo, source, row, browsePath));
        }
      }
    }
    addCargoDynamicRootEntries(repo, browsePath, merged);
    if (repo.format() == RepositoryFormat.TERRAFORM
        && terraformBrowseService != null
        && isTerraformProviderTypePath(parent)
        && merged.values().stream().anyMatch(entry -> !entry.leaf())) {
      BrowseEntry versions = terraformBrowseService.versionsJson(repo, parent);
      merged.putIfAbsent(versions.path(), versions);
    }
    List<BrowseEntry> entries = new ArrayList<>(merged.values());
    if (rIndexes != null) {
      entries.addAll(rIndexes.children(repo, parent, merged::containsKey));
    }
    if (repo.format() == RepositoryFormat.SWIFT && swiftBrowseService != null) {
      entries = swiftBrowseService.project(repo, sources, parent, entries);
    }
    // Final ordering: directories first then files, alphabetical within each bucket.
    entries = sorted(repo.format(), entries);
    return new BrowseListing(repo.name(), browsePath.publicParent(), entries);
  }

  BrowseListing list(
      String repository, String path, HttpServletRequest request) {
    return list(repository, path, null, request);
  }

  private static List<RepositoryRecord> selectSources(
      RepositoryRecord visibleRepository,
      List<RepositoryRecord> sources,
      String requestedSource) {
    if (requestedSource == null || requestedSource.isBlank()) return sources;
    String normalized = requestedSource.trim();
    return sources.stream()
        .filter(source -> source.name().equals(normalized))
        .findFirst()
        .map(List::of)
        .orElseThrow(() -> new ResponseStatusException(
            HttpStatus.BAD_REQUEST,
            "source is not available through " + visibleRepository.name()));
  }

  private static List<BrowseEntry> sorted(List<BrowseEntry> entries) {
    return sorted(null, entries);
  }

  private static List<BrowseEntry> sorted(
      RepositoryFormat format,
      List<BrowseEntry> entries) {
    entries = new ArrayList<>(entries);
    entries.sort((a, b) -> {
      if (format == RepositoryFormat.SWIFT) {
        boolean aManifestDirectory = !a.leaf() && "swift_manifests".equals(a.name());
        boolean bManifestDirectory = !b.leaf() && "swift_manifests".equals(b.name());
        if (aManifestDirectory != bManifestDirectory) {
          return aManifestDirectory ? 1 : -1;
        }
      }
      if (a.leaf() != b.leaf()) return a.leaf() ? 1 : -1;
      return a.path().compareTo(b.path());
    });
    return entries;
  }

  private static boolean isTerraformProviderTypePath(String path) {
    String[] parts = path.split("/");
    return parts.length == 4
        && "v1".equals(parts[0])
        && "providers".equals(parts[1]);
  }

  private static void addCargoDynamicRootEntries(
      RepositoryRecord repo,
      BrowsePath browsePath,
      LinkedHashMap<String, BrowseEntry> merged) {
    if (repo.format() != RepositoryFormat.CARGO || !browsePath.publicParent().isEmpty()) {
      return;
    }
    merged.putIfAbsent("config.json", new BrowseEntry(
        "config.json",
        "config.json",
        repo.name(),
        true,
        null,
        "application/json",
        null,
        null,
        RepositoryUrlPrefix.currentPath() + repo.name() + "/config.json"));
  }

  @GetMapping("/{repository}/attributes")
  public BrowseAssetDetailService.BrowseAssetDetail attributes(
      @PathVariable("repository") String repository,
      @RequestParam("path") String path,
      @RequestParam(value = "source", required = false) String source,
      HttpServletRequest request) {
    RepositoryRecord repo = repositoryDao.findByName(repository)
        .orElseThrow(() -> new RepositoryNotFoundException(repository));
    String normalizedPath = normalize(path);
    AuthenticatedSubject subject = currentOrAnonymous(request).orElseThrow(() ->
        new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Authentication required"));
    requireBrowse(subject, repo, normalizedPath);
    rejectHiddenPath(repo.format(), normalizedPath);
    return assetDetailService.detail(repo, normalizedPath, source);
  }

  private static void rejectHiddenPath(RepositoryFormat format, String path) {
    if (BrowseAssetVisibility.hidden(format, path)) {
      throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Asset not found");
    }
  }

  private BrowseEntry toEntry(
      RepositoryRecord visibleRepository,
      RepositoryRecord sourceRepository,
      BrowseNodeDao.BrowseChild row,
      BrowsePath browsePath) {
    String publicPath = browsePath.toPublicPath(row.path());
    return new BrowseEntry(
        row.displayName(),
        publicPath,
        sourceRepository.name(),
        row.leaf(),
        row.assetSize(),
        row.assetContentType(),
        row.assetSha1(),
        row.assetLastUpdatedAt(),
        row.leaf() && visibleRepository.format() == RepositoryFormat.OHPM
            ? ohpmBrowse.downloadUrl(visibleRepository, sourceRepository, publicPath)
            : row.leaf() ? BrowseDownloadUrls.asset(visibleRepository, downloadPath(
            visibleRepository.format(), sourceRepository, publicPath, row)) : null);
  }

  private String downloadPath(
      RepositoryFormat format,
      RepositoryRecord sourceRepository,
      String publicPath,
      BrowseNodeDao.BrowseChild row) {
    if (format == RepositoryFormat.ANSIBLEGALAXY) {
      return AnsibleGalaxyPathParser.ARTIFACT_BASE + row.displayName();
    }
    if (format == RepositoryFormat.CONDA) {
      return CondaBrowsePaths.toStoragePath(publicPath);
    }
    if (format == RepositoryFormat.CONAN && conanDao != null && row.assetId() != null) {
      return conanDao.findFileByAssetId(row.assetId())
          .filter(file -> file.coordinate().repositoryId() == sourceRepository.id())
          .map(BrowseController::conanFileRoute)
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.CONFLICT, "Conan Browse asset is missing its typed identity"));
    }
    if ((format == RepositoryFormat.APT || format == RepositoryFormat.ALPINE)
        && assetDao != null && row.assetId() != null) {
      return assetDao.findAssetById(row.assetId())
          .filter(asset -> asset.repositoryId() == sourceRepository.id())
          .map(asset -> asset.path())
          .orElse(row.path());
    }
    if (format == RepositoryFormat.R
        && assetDao != null && row.assetId() != null) {
      return assetDao.findAssetById(row.assetId())
          .filter(asset -> asset.repositoryId() == sourceRepository.id())
          .map(asset -> asset.path())
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.CONFLICT,
              "R Browse asset is missing its canonical download path"));
    }
    if (format == RepositoryFormat.HUGGINGFACE
        && assetDao != null && row.assetId() != null) {
      return assetDao.findAssetById(row.assetId())
          .filter(asset -> asset.repositoryId() == sourceRepository.id())
          .map(asset -> asset.path())
          .orElseThrow(() -> new ResponseStatusException(
              HttpStatus.CONFLICT,
              "Hugging Face Browse asset is missing its canonical download path"));
    }
    return row.path();
  }

  private static String conanFileRoute(ConanRegistryDao.AssetFile file) {
    ConanRegistryDao.RecipeCoordinate coordinate = file.coordinate();
    ConanReference reference = new ConanReference(
        coordinate.name(), coordinate.version(), coordinate.user(), coordinate.channel(),
        file.recipeRevision(), file.packageId(), file.packageRevision());
    return ConanPaths.fileRoute(reference, file.file().path());
  }

  private static void mergeEntry(LinkedHashMap<String, BrowseEntry> merged, BrowseEntry entry) {
    BrowseEntry existing = merged.get(entry.path());
    if (existing == null || (existing.leaf() && !entry.leaf())) {
      merged.put(entry.path(), entry);
    }
  }

  private static boolean isNpmInternalTarballDirectory(
      RepositoryRecord repo,
      String parent,
      BrowseNodeDao.BrowseChild row) {
    return repo.format() == RepositoryFormat.NPM
        && !parent.isEmpty()
        && !row.leaf()
        && "-".equals(row.displayName());
  }

  private static BrowsePath browsePath(RepositoryFormat format, String parent) {
    if (format != RepositoryFormat.PYPI) {
      return new BrowsePath(parent, parent, false);
    }
    if (parent.isEmpty()) {
      return new BrowsePath("packages", "", true);
    }
    return new BrowsePath("packages/" + parent, parent, true);
  }

  private record BrowsePath(String storageParent, String publicParent, boolean stripPypiPackages) {
    String toPublicPath(String storagePath) {
      if (!stripPypiPackages) return storagePath;
      if ("packages".equals(storagePath)) return "";
      if (storagePath.startsWith("packages/")) return storagePath.substring("packages/".length());
      return storagePath;
    }
  }

  private static String normalize(String path) {
    if (path == null) return "";
    String trimmed = path.trim();
    if (trimmed.isEmpty()) return "";
    // strip leading/trailing slashes — browse_node paths are stored without either
    while (trimmed.startsWith("/")) trimmed = trimmed.substring(1);
    while (trimmed.endsWith("/")) trimmed = trimmed.substring(0, trimmed.length() - 1);
    return trimmed;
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

  private void requireBrowse(AuthenticatedSubject subject, RepositoryRecord repository, String path) {
    AccessDecision decision = securityService.decide(
        subject.permissionSubject(),
        new RepositoryPermission(repository.name(), repository.format(), path, PermissionAction.BROWSE));
    if (!decision.allowed()) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, decision.reason());
    }
  }

  @ExceptionHandler(RepositoryNotFoundException.class)
  public ResponseEntity<Map<String, String>> handleNotFound(RepositoryNotFoundException e) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", e.getMessage()));
  }

  public record BrowseListing(String repository, String path, List<BrowseEntry> entries,
      @JsonInclude(JsonInclude.Include.NON_NULL) String continuationToken) {
    public BrowseListing(String repository, String path, List<BrowseEntry> entries) {
      this(repository, path, entries, null);
    }
  }

  public record BrowseEntry(
      String name,
      String path,
      String sourceRepository,
      boolean leaf,
      Long size,
      String contentType,
      String sha1,
      Instant lastUpdatedAt,
      String downloadUrl,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean readOnly) {
    public BrowseEntry(String name, String path, String sourceRepository, boolean leaf, Long size,
        String contentType, String sha1, Instant lastUpdatedAt, String downloadUrl) {
      this(name, path, sourceRepository, leaf, size, contentType, sha1, lastUpdatedAt, downloadUrl, false);
    }
  }
}
