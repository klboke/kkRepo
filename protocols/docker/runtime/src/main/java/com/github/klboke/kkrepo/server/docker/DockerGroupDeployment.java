package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.persistence.jdbc.api.DockerUploadDao;
import com.github.klboke.kkrepo.persistence.jdbc.api.model.docker.DockerUploadSessionRecord;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerPath;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import org.springframework.stereotype.Service;

/** The connector and token belong to the group. All durable writes belong to its designated member. */
@Service
public class DockerGroupDeployment {
  private final RepositoryRuntimeRegistry registry;
  private final AccessDecisionService access;
  private final DockerUploadDao sessions;
  private final DockerUploadService uploads;
  private final DockerHostedService hosted;
  private final DockerGroupReferences references;

  public DockerGroupDeployment(
      RepositoryRuntimeRegistry registry, AccessDecisionService access, DockerUploadDao sessions,
      DockerUploadService uploads, DockerHostedService hosted, DockerGroupReferences references) {
    this.registry = registry;
    this.access = access;
    this.sessions = sessions;
    this.uploads = uploads;
    this.hosted = hosted;
    this.references = references;
  }

  record Route(RepositoryRuntime group, RepositoryRuntime writer, AuthenticatedSubject subject,
      DockerUploadSessionRecord session) {}

  Route resolve(RepositoryRuntime entry, DockerPath path, AuthenticatedSubject subject) {
    // Re-read the ordered members and their policies on each write, including resumptions on another node.
    RepositoryRuntime group = registry.resolveFreshById(entry.id())
        .filter(r -> r.isGroup() && r.format() == RepositoryFormat.DOCKER && r.name().equals(entry.name()))
        .orElseThrow(() -> new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, entry.name()));
    if (group.dockerWritableMember() == null || group.members().isEmpty()) {
      throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported repository type", 405);
    }
    RepositoryRuntime writer = group.members().getFirst();
    if (!group.online() || !writer.online() || !writer.isHosted() || writer.format() != RepositoryFormat.DOCKER
        || !group.dockerWritableMember().equals(writer.name())) {
      throw new DockerProtocolException(DockerErrorCode.DENIED, "Docker group write target is unavailable", 403);
    }
    require(subject, group, writer, path.imageName(), path.kind() == DockerPath.Kind.MANIFEST
        ? PermissionAction.EDIT : PermissionAction.ADD);
    DockerUploadSessionRecord session = null;
    if (path.kind() == DockerPath.Kind.UPLOAD_SESSION) {
      // The immutable session identity is shared across replicas. Never redirect a UUID on reconfiguration.
      session = sessions.findSession(path.uploadUuid())
          .filter(s -> s.repositoryId() == writer.id() && path.imageName().equals(s.imageName())
              && s.attributes() != null && s.attributes().get(DockerUploadService.ENTRY_GROUP) instanceof Number id
              && id.longValue() == group.id())
          .orElseThrow(() -> new DockerProtocolException(DockerErrorCode.BLOB_UPLOAD_UNKNOWN, path.uploadUuid()));
    }
    return new Route(group, writer, subject, session);
  }

  DockerUploadService.UploadStatus uploadStatus(Route route) {
    // A status request can use the validated snapshot. Mutations still lock and recheck the session.
    return uploads.statusFromSession(route.writer(), route.session());
  }

  DockerUploadService.UploadStatus start(
      Route route, String image, String mount, String from, RepositoryRuntime source, String remoteAddr) {
    DockerHostedService.ensureMutationsAllowed(route.writer(), "uploading Docker blobs");
    if (source != null) {
      DockerPathParser.validateImageName(from);
      source = references.mountSource(source, from, DockerDigest.parse(mount));
    }
    return uploads.start(route.writer(), image, mount, from, source, route.subject().userId(),
        remoteAddr, route.group().id());
  }

  DockerResponse publish(Route route, DockerPath path, InputStream body, String contentType,
      List<String> tags, String remoteAddr) throws IOException {
    String image = path.imageName();
    return hosted.putManifest(route.writer(), image, path.reference(), body, contentType, tags,
        route.subject().userId(), remoteAddr, missing -> {
          require(route.subject(), route.group(), route.writer(), image, PermissionAction.ADD);
          requirePermission(route.subject(), route.group(), image, PermissionAction.READ);
          references.importMissing(route.group(), route.writer(), image, missing, route.subject().userId(), remoteAddr);
        });
  }

  private void require(AuthenticatedSubject subject, RepositoryRuntime group, RepositoryRuntime writer,
      String image, PermissionAction action) {
    requirePermission(subject, group, image, action);
    requirePermission(subject, writer, image, action);
  }

  private void requirePermission(
      AuthenticatedSubject subject, RepositoryRuntime repository, String image, PermissionAction action) {
    if (subject == null || !access.decide(subject.permissionSubject(),
        new RepositoryPermission(repository.name(), RepositoryFormat.DOCKER, image, action)).allowed()) {
      throw new DockerProtocolException(DockerErrorCode.DENIED, "Docker group deployment is not permitted", 403);
    }
  }
}
