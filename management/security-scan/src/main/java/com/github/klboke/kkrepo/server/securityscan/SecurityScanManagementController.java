package com.github.klboke.kkrepo.server.securityscan;

import com.github.klboke.kkrepo.persistence.jdbc.api.InvalidScanCompletionCursorException;
import com.github.klboke.kkrepo.persistence.jdbc.api.ScanPolicyReferenceConflictException;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.FindingGroupBy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.RepositoryScanConfig;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanPolicy;
import com.github.klboke.kkrepo.persistence.jdbc.api.SecurityScanDao.ScanWaiver;
import com.github.klboke.kkrepo.security.scan.ScanEnums.Severity;
import com.github.klboke.kkrepo.security.scan.ScanEnums.TaskStatus;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.AssetDetail;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.ConfigCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.CursorPage;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingArtifactPage;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingFilter;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingGroupView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingWaiverContext;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.FindingWaiverDetail;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.Overview;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverContext;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PackageWaiverResult;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PolicyCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.PolicyView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.RepositoryView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.RunView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.TaskView;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.WaiverCommand;
import com.github.klboke.kkrepo.server.securityscan.SecurityScanManagementService.WaiverView;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Map;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/internal/security/scanning")
public class SecurityScanManagementController {
  private static final MediaType CYCLONEDX =
      MediaType.parseMediaType("application/vnd.cyclonedx+json");

  private final SecurityScanManagementService service;
  private final SecurityScanMutationService mutations;

  public SecurityScanManagementController(
      SecurityScanManagementService service, SecurityScanMutationService mutations) {
    this.service = service;
    this.mutations = mutations;
  }

  @ExceptionHandler(InvalidScanCompletionCursorException.class)
  public ResponseEntity<Map<String, String>> invalidCompletionCursor() {
    return ResponseEntity.badRequest().body(Map.of("message", "Invalid completion cursor timestamp"));
  }

  @ExceptionHandler(ScanPolicyReferenceConflictException.class)
  public ResponseEntity<Map<String, String>> deletedPolicyReference(
      ScanPolicyReferenceConflictException conflict) {
    return ResponseEntity.status(409).body(Map.of("message", conflict.getMessage()));
  }

  @ExceptionHandler(ScanPolicyDeletionConflictException.class)
  public ResponseEntity<Map<String, String>> policyDeletionConflict(
      ScanPolicyDeletionConflictException conflict) {
    return ResponseEntity.status(409).body(Map.of(
        "code", conflict.code(), "message", conflict.getReason()));
  }

  @GetMapping("/capability")
  public Map<String, Boolean> capability(HttpServletRequest request) {
    actor(request);
    return Map.of("deploymentEnabled", service.deploymentEnabled());
  }

  @GetMapping("/summary")
  public Overview summary(HttpServletRequest request) {
    return service.overview(actor(request));
  }

  @GetMapping("/repositories")
  public CursorPage<RepositoryView> repositories(
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      HttpServletRequest request) {
    return service.repositoryPage(actor(request), query, after, limit);
  }

  @GetMapping("/tasks")
  public CursorPage<TaskView> tasks(
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "status", required = false) TaskStatus status,
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      @RequestParam(name = "sort", required = false) String sort,
      @RequestParam(name = "direction", required = false) String direction,
      @RequestParam(name = "cursor", required = false) String cursor,
      HttpServletRequest request) {
    return service.taskPage(actor(request), repositoryId, status, query, after, limit, sort, direction, cursor);
  }

  @GetMapping("/runs")
  public CursorPage<RunView> runs(
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      @RequestParam(name = "sort", required = false) String sort,
      @RequestParam(name = "direction", required = false) String direction,
      @RequestParam(name = "cursor", required = false) String cursor,
      HttpServletRequest request) {
    return service.runPage(actor(request), repositoryId, query, after, limit, sort, direction, cursor);
  }

  @GetMapping("/findings")
  public CursorPage<FindingView> findings(
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "runId", required = false) Long runId,
      @RequestParam(name = "severity", required = false) Severity severity,
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      @RequestParam(name = "currentOnly", defaultValue = "false") boolean currentOnly,
      @RequestParam(name = "hideWaived", defaultValue = "false") boolean hideWaived,
      @RequestParam(name = "packageName", required = false) String packageName,
      @RequestParam(name = "installedVersion", required = false) String installedVersion,
      @RequestParam(name = "artifactFormat", required = false) String artifactFormat,
      @RequestParam(name = "artifactNamespace", required = false) String artifactNamespace,
      @RequestParam(name = "artifactName", required = false) String artifactName,
      @RequestParam(name = "artifactVersion", required = false) String artifactVersion,
      HttpServletRequest request) {
    return service.findingPage(
        actor(request), repositoryId, runId, severity, query, after, limit, currentOnly,
        new FindingFilter(hideWaived, packageName, installedVersion, artifactFormat,
            artifactNamespace, artifactName, artifactVersion));
  }

  @GetMapping("/findings/groups")
  public CursorPage<FindingGroupView> findingGroups(
      @RequestParam(name = "groupBy") FindingGroupBy groupBy,
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "severity", required = false) Severity severity,
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "cursor", required = false) String cursor,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      @RequestParam(name = "currentOnly", defaultValue = "true") boolean currentOnly,
      @RequestParam(name = "hideWaived", defaultValue = "false") boolean hideWaived,
      @RequestParam(name = "packageName", required = false) String packageName,
      @RequestParam(name = "installedVersion", required = false) String installedVersion,
      @RequestParam(name = "artifactFormat", required = false) String artifactFormat,
      @RequestParam(name = "artifactNamespace", required = false) String artifactNamespace,
      @RequestParam(name = "artifactName", required = false) String artifactName,
      @RequestParam(name = "artifactVersion", required = false) String artifactVersion,
      HttpServletRequest request) {
    return service.findingGroupPage(
        actor(request), groupBy, repositoryId, severity, query, cursor, limit, currentOnly,
        new FindingFilter(hideWaived, packageName, installedVersion, artifactFormat,
            artifactNamespace, artifactName, artifactVersion));
  }

  @GetMapping("/findings/{findingId}/artifacts")
  public FindingArtifactPage findingArtifacts(
      @PathVariable("findingId") long findingId,
      @RequestParam(name = "afterRepositoryId", defaultValue = "0") long afterRepositoryId,
      @RequestParam(name = "afterAssetId", defaultValue = "0") long afterAssetId,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      @RequestParam(name = "currentOnly", defaultValue = "false") boolean currentOnly,
      HttpServletRequest request) {
    return service.findingArtifacts(
        actor(request), findingId, afterRepositoryId, afterAssetId, limit, currentOnly);
  }

  @GetMapping("/findings/{findingId}/waiver-context")
  public FindingWaiverContext findingWaiverContext(
      @PathVariable("findingId") long findingId,
      @RequestParam(name = "currentOnly", defaultValue = "false") boolean currentOnly,
      HttpServletRequest request) {
    return service.findingWaiverContext(actor(request), findingId, currentOnly);
  }

  @GetMapping("/findings/{findingId}/waivers")
  public FindingWaiverDetail findingWaivers(
      @PathVariable("findingId") long findingId,
      @RequestParam(name = "currentOnly", defaultValue = "false") boolean currentOnly,
      HttpServletRequest request) {
    return service.findingWaivers(actor(request), findingId, currentOnly);
  }

  @GetMapping("/assets/{assetId}")
  public AssetDetail asset(
      @PathVariable("assetId") long assetId, HttpServletRequest request) {
    return service.asset(actor(request), assetId);
  }

  @PostMapping("/assets/{assetId}/rescan")
  public Map<String, Long> rescan(
      @PathVariable("assetId") long assetId, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    long taskId = mutations.rescan(request, actor, assetId);
    return Map.of("taskId", taskId);
  }

  @PostMapping("/tasks/{taskId}/retry")
  public Map<String, Object> retry(
      @PathVariable("taskId") long taskId, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    mutations.retry(request, actor, taskId);
    return Map.of("taskId", taskId, "status", "PENDING");
  }

  @PostMapping("/tasks/{taskId}/cancel")
  public Map<String, Object> cancel(
      @PathVariable("taskId") long taskId, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    mutations.cancel(request, actor, taskId);
    return Map.of("taskId", taskId, "status", "CANCELLED");
  }

  @GetMapping("/repositories/{repositoryId}/config")
  public RepositoryScanConfig repositoryConfig(
      @PathVariable("repositoryId") long repositoryId, HttpServletRequest request) {
    return service.repositoryConfig(actor(request), repositoryId);
  }

  @PutMapping("/repositories/{repositoryId}/config")
  public RepositoryScanConfig updateRepositoryConfig(
      @PathVariable("repositoryId") long repositoryId,
      @RequestBody ConfigCommand command,
      HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    return mutations.updateRepositoryConfig(
        request, actor, repositoryId, command);
  }

  @GetMapping("/policies")
  public CursorPage<PolicyView> policies(
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      HttpServletRequest request) {
    return service.policyPage(actor(request), query, after, limit);
  }

  @GetMapping("/policies/options")
  public CursorPage<ScanPolicy> policyOptions(
      @RequestParam(name = "assignedPolicyId", required = false) Long assignedPolicyId,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      HttpServletRequest request) {
    return service.policyOptionPage(actor(request), assignedPolicyId, after, limit);
  }

  @PostMapping("/policies")
  public ScanPolicy createPolicy(
      @RequestBody PolicyCommand command, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    return mutations.createPolicy(request, actor, command);
  }

  @PutMapping("/policies/{policyId}")
  public ScanPolicy revisePolicy(
      @PathVariable("policyId") long policyId,
      @RequestBody PolicyCommand command,
      HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    return mutations.revisePolicy(request, actor, policyId, command);
  }

  @DeleteMapping("/policies/{policyId}")
  public ResponseEntity<Void> deletePolicy(
      @PathVariable("policyId") long policyId, HttpServletRequest request) {
    mutations.deletePolicy(request, actor(request), policyId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/waivers")
  public CursorPage<WaiverView> waivers(
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "q", required = false) String query,
      @RequestParam(name = "after", defaultValue = "0") long after,
      @RequestParam(name = "limit", defaultValue = "25") int limit,
      HttpServletRequest request) {
    return service.waiverPage(actor(request), repositoryId, query, after, limit);
  }

  @PostMapping("/waivers")
  public ScanWaiver createWaiver(
      @RequestBody WaiverCommand command, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    return mutations.createWaiver(request, actor, command);
  }

  @GetMapping("/waivers/package-context")
  public PackageWaiverContext packageWaiverContext(
      @RequestParam(name = "packageName") String packageName,
      @RequestParam(name = "installedVersion", required = false) String installedVersion,
      @RequestParam(name = "repositoryId", required = false) Long repositoryId,
      @RequestParam(name = "allRepositories", defaultValue = "false") boolean allRepositories,
      HttpServletRequest request) {
    return service.packageWaiverContext(
        actor(request), packageName, installedVersion, repositoryId, allRepositories);
  }

  @PostMapping("/waivers/package")
  public PackageWaiverResult createPackageWaiver(
      @RequestBody PackageWaiverCommand command, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    return mutations.createPackageWaiver(request, actor, command);
  }

  @DeleteMapping("/waivers/{waiverId}")
  public ResponseEntity<Void> deleteWaiver(
      @PathVariable("waiverId") long waiverId, HttpServletRequest request) {
    AuthenticatedSubject actor = actor(request);
    mutations.deleteWaiver(request, actor, waiverId);
    return ResponseEntity.noContent().build();
  }

  @GetMapping("/sboms/{sbomId}")
  public ResponseEntity<InputStreamResource> sbom(
      @PathVariable("sbomId") long sbomId, HttpServletRequest request) {
    var download = service.sbom(actor(request), sbomId);
    return ResponseEntity.ok()
        .contentType(CYCLONEDX)
        .cacheControl(CacheControl.noStore())
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            "attachment; filename=\"kkrepo-sbom-" + sbomId + ".cdx.json\"")
        .header("X-Content-Type-Options", "nosniff")
        .body(new InputStreamResource(download.input()));
  }

  private static AuthenticatedSubject actor(HttpServletRequest request) {
    Object value = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (value instanceof AuthenticatedSubject actor) return actor;
    throw new ResponseStatusException(
        org.springframework.http.HttpStatus.UNAUTHORIZED, "Authentication required");
  }
}
