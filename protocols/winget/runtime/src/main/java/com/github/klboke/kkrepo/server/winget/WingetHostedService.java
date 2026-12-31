package com.github.klboke.kkrepo.server.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.WritePolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityAuditDao;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.blob.TempBlobFiles;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.raw.RawHostedService;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.IOException;
import java.net.URI;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

@Service
public class WingetHostedService {
  private final RepositoryDao repositories;
  private final WingetAssets assets;
  private final AccessDecisionService decisions;
  private final TransactionTemplate transaction;
  private final SecurityAuditDao audit;
  private final WingetAuthentication authentication;

  public WingetHostedService(RepositoryDao repositories, WingetAssets assets, AccessDecisionService decisions,
      PlatformTransactionManager transaction, SecurityAuditDao audit, WingetAuthentication authentication) {
    this.repositories = repositories;
    this.assets = assets;
    this.decisions = decisions;
    this.transaction = new TransactionTemplate(transaction);
    this.audit = audit;
    this.authentication = authentication;
  }

  public ObjectNode manifest(long repo, String id, String version, String market) {
    ObjectNode document = assets.document(repo, id, version, true);
    return document == null ? null : WingetManifest.select(document, version, market);
  }

  public JsonNode read(long repo, WingetResource resource) {
    var document = assets.document(repo, resource.id(), null, true);
    checkSpelling(document, resource.id());
    return resource.read(document);
  }

  private static void checkSpelling(ObjectNode document, String id) {
    if (document != null && !document.get("PackageIdentifier").asText().equals(id)) {
      throw WingetResource.missing();
    }
  }

  public void write(RepositoryRuntime repo, WingetResource resource, String path, ObjectNode input,
      AuthenticatedSubject subject, String remoteAddr) {
    write(repo, resource, path, input, subject, remoteAddr, Map.of());
  }

  /** Publish matched installers and manifest bindings together. Stage large bodies outside the SQL lock. */
  public List<String> upload(RepositoryRuntime repo, ObjectNode input, List<MultipartFile> installers,
      AuthenticatedSubject subject, String remoteAddr) throws IOException {
    String id = WingetManifest.validate(input, false, true);
    var references = WingetInstaller.files(input);
    var prepared = new LinkedHashMap<String, RawHostedService.PreparedFile>();
    var paths = new ArrayList<String>();
    for (var part : input.path("Versions")) {
      paths.add(id + "/" + part.get("PackageVersion").asText() + "/manifest.json");
    }
    try {
      for (var attachment : installers) {
        try (var stream = attachment.getInputStream()) {
          var upload = assets.stage(repo, stream);
          try {
            var matches = references.stream().filter(i -> i.sha256().equalsIgnoreCase(upload.digests().sha256()))
                .map(WingetInstaller::path).distinct().toList();
            require(!matches.isEmpty() && upload.digests().size() > 0, "InstallerSha256");
            for (String path : matches) {
              require(!prepared.containsKey(path), "Duplicate installer");
              var permission = new RepositoryPermission(repo.name(), repo.format(), path, PermissionAction.ADD);
              if (!decisions.decideAllFresh(subject.permissionSubject(), List.of(permission)).get(permission).allowed()) {
                throw new Failure(403, "Permission denied");
              }
              prepared.put(path, assets.prepare(repo, path, upload));
              paths.add(path);
            }
          } finally {
            TempBlobFiles.deleteQuietly(upload.file());
          }
        }
      }
      write(repo, WingetResource.parse("packageManifests"), "packageManifests", input, subject, remoteAddr, prepared);
      return paths;
    } finally {
      prepared.values().forEach(RawHostedService.PreparedFile::close);
    }
  }

  private void write(RepositoryRuntime repo, WingetResource resource, String path, ObjectNode input,
      AuthenticatedSubject subject, String remoteAddr, Map<String, RawHostedService.PreparedFile> prepared) {
    String id = resource.target(input);
    String method = input == null ? "DELETE" : resource.collection() ? "POST" : "PUT";
    String destination = resource.collection()
        ? path + "/" + switch (resource.kind()) {
          case MANIFEST, PACKAGE -> id;
          case VERSION -> input.get("PackageVersion").asText();
          case LOCALE -> input.get("PackageLocale").asText();
          case INSTALLER -> input.get("InstallerIdentifier").asText();
        } : path;
    PermissionAction action = input == null ? PermissionAction.DELETE :
        resource.collection() ? PermissionAction.ADD : PermissionAction.EDIT;
    transaction.executeWithoutResult(status -> {
      var current = repositories.lockByName(repo.name())
          .filter(r -> r.online() && r.id() == repo.id() && r.type() == repo.type() && repo.isHosted())
          .orElseThrow(WingetResource::missing);
      var permission = new RepositoryPermission(current.name(), current.format(), destination, action);
      if (!decisions.decideAllFresh(subject.permissionSubject(), List.of(permission)).get(permission).allowed()) {
        throw new Failure(403, "Permission denied");
      }
      var policy = WritePolicy.parse(current.writePolicy());
      boolean allowed = switch (action) {
        case ADD -> policy.checkCreateAllowed();
        case EDIT -> policy.checkUpdateAllowed();
        case DELETE -> policy.checkDeleteAllowed();
        default -> false;
      };
      if (!allowed) throw new Failure(403, "Write policy prohibits this operation");
      ObjectNode document = assets.document(repo.id(), id, null, false);
      if (resource.id() != null) checkSpelling(document, id);
      ObjectNode next = resource.mutate(document == null ? null : document.deepCopy(), input);
      if (document != null && input != null && !resource.collection()
          && (resource.kind() == WingetResource.Kind.MANIFEST || resource.kind() == WingetResource.Kind.INSTALLER)) {
        restoreInstallerOrigins(repo, document, next);
      }
      if (next != null) WingetSearch.project(next);
      assets.replace(repo, id, document, next, subject.userId(), remoteAddr);
      prepared.forEach((file, content) -> {
        var add = new RepositoryPermission(current.name(), current.format(), file, PermissionAction.ADD);
        if (!decisions.decideAllFresh(subject.permissionSubject(), List.of(add)).get(add).allowed()) {
          throw new Failure(403, "Permission denied");
        }
        assets.attach(repo, file, content, subject.userId(), remoteAddr, false);
      });
      audit.insert(new SecurityAuditDao.AuditLogRecord(LocalDateTime.now(ZoneOffset.UTC),
          subject.source(), subject.userId(), subject.realmId(), subject.apiKeyId(), remoteAddr, method,
          "/repository/" + repo.name() + "/" + path, action.name(), input == null ? 204 : 201, "SUCCESS",
          Map.of("package", id, "resource", resource.kind().name())));
    });
  }

  /** Publishing tools merge new versions into the GET response. Undo only projections of
   * existing local attachments. The same repository can be reached through different replicas. */
  private void restoreInstallerOrigins(RepositoryRuntime repo, ObjectNode previous, ObjectNode next) {
    String prefix = RepositoryUrlPrefix.currentPath() + repo.name() + "/";
    var advertised = object();
    authentication.describe(repo.name(), advertised);
    // Multiple installer records can share one local file but have distinct publisher
    // URLs. InstallerIdentifier is scoped to a version and survives GET/PUT reordering.
    var local = new LinkedHashMap<String, Map<String, WingetInstaller>>();
    for (var file : assets.availableInstallers(repo, WingetInstaller.files(previous))) {
      local.computeIfAbsent(file.path(), ignored -> new LinkedHashMap<>())
          .put(key(file.item().path("InstallerIdentifier").asText()), file);
    }
    if (local.isEmpty()) return;
    for (var version : next.path("Versions")) {
      for (var node : version.path("Installers")) {
        if (!WingetInstaller.isDownload(node) || (node.hasNonNull("Authentication")
            && !node.get("Authentication").equals(advertised.get("Authentication")))) continue;
        var uri = URI.create(node.get("InstallerUrl").asText());
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) continue;
        int start = uri.getPath().lastIndexOf(prefix);
        if (start < 0) continue;
        var origins = local.get(uri.getPath().substring(start + prefix.length()));
        if (origins == null) continue;
        var old = origins.size() == 1 ? origins.values().iterator().next()
            : origins.get(key(node.path("InstallerIdentifier").asText()));
        if (old == null || !old.version().equals(version.path("PackageVersion").asText())
            || !old.sha256().equalsIgnoreCase(node.path("InstallerSha256").asText())) continue;
        ((ObjectNode) node).put("InstallerUrl", old.url()).remove("Authentication");
      }
    }
  }
}
