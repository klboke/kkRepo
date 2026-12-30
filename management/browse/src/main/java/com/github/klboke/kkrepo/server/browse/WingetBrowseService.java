package com.github.klboke.kkrepo.server.browse;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.RepositoryRecord;
import com.github.klboke.kkrepo.protocol.winget.WingetProtocol;
import com.github.klboke.kkrepo.server.browse.BrowseController.BrowseEntry;
import com.github.klboke.kkrepo.server.browse.BrowseController.BrowseListing;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.winget.WingetService;
import java.util.ArrayList;
import java.util.List;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

/** Project the same ordered, authorized package catalog as the client. Manifests are not blob assets. */
@Service
public class WingetBrowseService {
  private final RepositoryRuntimeRegistry repositories;
  private final WingetService service;
  private final AccessDecisionService decisions;

  public WingetBrowseService(RepositoryRuntimeRegistry repositories, WingetService service,
      AccessDecisionService decisions) {
    this.repositories = repositories;
    this.service = service;
    this.decisions = decisions;
  }

  BrowseListing list(RepositoryRecord repo, AuthenticatedSubject subject, String query, String token) {
    var runtime = repositories.resolveFreshById(repo.id())
        .filter(r -> r.online() && r.name().equals(repo.name()) && r.format() == repo.format())
        .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Repository unavailable"));
    var read = new RepositoryPermission(repo.name(), repo.format(), "manifestSearch", PermissionAction.READ);
    var grant = decisions.decideAllFresh(subject.permissionSubject(), List.of(read)).get(read);
    if (grant == null || !grant.allowed()) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    var body = WingetProtocol.object();
    if (query == null || query.isBlank()) body.put("FetchAllManifests", true);
    else body.putObject("Query").put("KeyWord", query.trim()).put("MatchType", "Substring");
    try {
      var result = service.page(runtime, subject, body, token);
      if (result == null) return new BrowseListing(repo.name(), "", List.of());
      var checks = new ArrayList<RepositoryPermission>();
      for (var item : result.path("Data")) {
        String id = item.get("PackageIdentifier").textValue();
        checks.add(new RepositoryPermission(repo.name(), repo.format(), "packageManifests/" + id,
            PermissionAction.BROWSE));
      }
      var grants = decisions.decideAllFresh(subject.permissionSubject(), checks);
      var entries = new ArrayList<BrowseEntry>();
      for (var check : checks) {
        if (grants.get(check) == null || !grants.get(check).allowed()) continue;
        String path = check.pathPattern();
        String id = path.substring("packageManifests/".length());
        entries.add(new BrowseEntry(id, id, repo.name(), true, null, "application/json", null, null,
            BrowseDownloadUrls.asset(repo, path), true));
      }
      return new BrowseListing(repo.name(), "", entries, result.path("ContinuationToken").asText(null));
    } catch (WingetProtocol.Failure error) {
      throw new ResponseStatusException(HttpStatus.valueOf(error.status), error.getMessage());
    }
  }
}
