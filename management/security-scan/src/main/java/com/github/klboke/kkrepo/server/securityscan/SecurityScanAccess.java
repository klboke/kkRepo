package com.github.klboke.kkrepo.server.securityscan;

import static com.github.klboke.kkrepo.server.securityscan.SecurityScanRequests.notFound;

import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryType;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.RepositoryScanConfig;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanTask;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.AssetRecord;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.security.SecurityManagementService;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongFunction;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** Repository visibility and management permission checks shared by scan and waiver operations. */
final class SecurityScanAccess {
  private final SecurityScanDao scans;
  private final RepositoryDao repositories;
  private final SecurityManagementService security;
  private final SecurityScanRepositoryScope repositoryScope;

  SecurityScanAccess(SecurityScanDao scans, RepositoryDao repositories,
      SecurityManagementService security, SecurityScanRepositoryScope repositoryScope) {
    this.scans = scans;
    this.repositories = repositories;
    this.security = security;
    this.repositoryScope = repositoryScope;
  }

  void requireVisibleRun(AuthenticatedSubject actor, long runId) {
    if (scans.findRun(runId).isEmpty()) throw notFound("Scan run not found");
    requireAnyVisibleRepository(actor, scans.listRepositoryIdsForRun(runId));
  }

  void requireAnyVisibleRepository(AuthenticatedSubject actor, List<Long> repositoryIds) {
    boolean visible = repositoryIds.stream().anyMatch(repositoryId -> {
      try {
        requireVisibleRepository(actor, repositoryId);
        return true;
      } catch (ResponseStatusException ignored) {
        return false;
      }
    });
    if (!visible) throw notFound("Security scan object not found");
  }

  List<RepositoryRecord> visibleRepositories(AuthenticatedSubject actor) {
    return repositories.list().stream()
        .filter(repository -> canBrowse(actor, repository))
        .sorted(Comparator.comparing(RepositoryRecord::name))
        .toList();
  }

  Set<Long> visibleRepositoryIds(AuthenticatedSubject actor) {
    return visibleRepositories(actor).stream()
        .map(RepositoryRecord::id)
        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
  }

  RepositoryRecord requireVisibleRepository(
      AuthenticatedSubject actor, long repositoryId) {
    RepositoryRecord repository = repositories.findById(repositoryId)
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canBrowse(actor, repository)) throw notFound("Repository not found");
    return repository;
  }

  RepositoryRecord requireRepositoryAdmin(
      AuthenticatedSubject actor, long repositoryId) {
    RepositoryRecord repository = repositories.findById(repositoryId)
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canAdministerRepository(actor, repository)) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Repository administration required");
    }
    return repository;
  }

  void requireTaskAdmin(AuthenticatedSubject actor, ScanTask task) {
    RepositoryRecord source = repositories.findById(task.repositoryId())
        .orElseThrow(() -> notFound("Repository not found"));
    if (!canAdministerTask(actor, task, source)) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Repository administration required");
    }
  }

  private boolean canAdministerTask(
      AuthenticatedSubject actor, ScanTask task, RepositoryRecord source) {
    if (canAdministerRepository(actor, source)) return true;
    return repositoryScope.effectiveConfigsForSource(task.repositoryId()).stream()
        .filter(config -> config.profileId() == task.profileId())
        .map(RepositoryScanConfig::repositoryId)
        .map(repositories::findById)
        .flatMap(Optional::stream)
        .anyMatch(context -> canAdministerRepository(actor, context));
  }

  boolean isAssetInRepositoryContext(
      RepositoryRecord repository, AssetRecord asset) {
    return isAssetInRepositoryContext(repository, asset, repositoryScope::sourceRepositoryIds);
  }

  boolean isAssetInRepositoryContext(
      RepositoryRecord repository, AssetRecord asset, LongFunction<List<Long>> groupSources) {
    if (repository.id() == null) return false;
    if (repository.id() == asset.repositoryId()) return true;
    return repository.type() == RepositoryType.GROUP
        && groupSources.apply(repository.id()).contains(asset.repositoryId());
  }

  boolean canAdministerRepository(
      AuthenticatedSubject actor, RepositoryRecord repository) {
    return security.decide(
        actor.permissionSubject(),
        new RepositoryPermission(
            repository.name(), repository.format(), "*", PermissionAction.ADMIN)).allowed();
  }

  boolean canBrowse(AuthenticatedSubject actor, RepositoryRecord repository) {
    return security.decide(
        actor.permissionSubject(),
        new RepositoryPermission(
            repository.name(), repository.format(), "*", PermissionAction.BROWSE)).allowed();
  }

  boolean hasScanPermission(AuthenticatedSubject actor, String action) {
    return security.decide(actor.permissionSubject(), "nexus:security-scanning:" + action).allowed();
  }

  void requireGlobalRead(AuthenticatedSubject actor) {
    if (!hasScanPermission(actor, "read")) {
      throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Security scan view permission required");
    }
  }

  void requireGlobalWrite(AuthenticatedSubject actor) {
    if (!hasScanPermission(actor, "update")) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Security administration permission required");
    }
  }

  void requireWaiverPermission(AuthenticatedSubject actor, String action) {
    if (!security.decide(
        actor.permissionSubject(), "nexus:security-scanning-waivers:" + action).allowed()) {
      throw new ResponseStatusException(
          HttpStatus.FORBIDDEN, "Security scan waiver approval permission required");
    }
  }
}
