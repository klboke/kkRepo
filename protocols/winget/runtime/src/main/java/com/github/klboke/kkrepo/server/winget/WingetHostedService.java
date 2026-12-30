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
import com.github.klboke.kkrepo.persistence.jdbc.api.WingetDao;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetProtocol;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.protocol.winget.WingetSearch;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class WingetHostedService {
  private final RepositoryDao repositories;
  private final WingetDao dao;
  private final AccessDecisionService decisions;
  private final TransactionTemplate transaction;
  private final SecurityAuditDao audit;

  public WingetHostedService(RepositoryDao repositories, WingetDao dao, AccessDecisionService decisions,
      PlatformTransactionManager transaction, SecurityAuditDao audit) {
    this.repositories = repositories;
    this.dao = dao;
    this.decisions = decisions;
    this.transaction = new TransactionTemplate(transaction);
    this.audit = audit;
  }

  private ObjectNode load(long repo, String id) {
    return dao.document(repo, key(id)).map(WingetProtocol::stored).orElse(null);
  }

  public ObjectNode manifest(long repo, String id, String version, String market) {
    ObjectNode document = load(repo, id);
    return document == null ? null : WingetManifest.select(document, version, market);
  }

  public JsonNode read(long repo, WingetResource resource) {
    var document = load(repo, resource.id());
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
      ObjectNode document = load(repo.id(), id);
      if (resource.id() != null) checkSpelling(document, id);
      ObjectNode next = resource.mutate(document, input);
      if (next == null) dao.delete(repo.id(), key(id));
      else {
        ObjectNode projection = WingetSearch.project(next);
        dao.save(repo.id(), key(id), next.get("PackageIdentifier").asText(), next.toString(),
            projection == null ? null : projection.toString(), WingetSearch.terms(projection));
      }
      audit.insert(new SecurityAuditDao.AuditLogRecord(LocalDateTime.now(ZoneOffset.UTC),
          subject.source(), subject.userId(), subject.realmId(), subject.apiKeyId(), remoteAddr, method,
          "/repository/" + repo.name() + "/" + path, action.name(), input == null ? 204 : 201, "SUCCESS",
          Map.of("package", id, "resource", resource.kind().name())));
    });
  }
}
