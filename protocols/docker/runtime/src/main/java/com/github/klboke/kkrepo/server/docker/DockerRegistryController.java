package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.server.runtime.DownloadHandoff;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;

import com.github.klboke.kkrepo.auth.AccessDecisionService;
import com.github.klboke.kkrepo.auth.PermissionAction;
import com.github.klboke.kkrepo.auth.RepositoryPermission;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.protocol.docker.DockerConstants;
import com.github.klboke.kkrepo.protocol.docker.DockerDigest;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerPath;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingSelector;
import com.github.klboke.kkrepo.staging.StagingService;
import com.github.klboke.kkrepo.server.security.ForwardedHeaderPolicy;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.InputStreamResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v2")
public class DockerRegistryController {
  private DownloadHandoff downloadOffload;

  @org.springframework.beans.factory.annotation.Autowired
  public void setDownloadOffload(DownloadHandoff downloadOffload) {
    this.downloadOffload = downloadOffload;
  }

  private RepositoryPathPolicy routingPolicy;

  @org.springframework.beans.factory.annotation.Autowired
  void setRoutingPolicy(RepositoryPathPolicy policy) {
    this.routingPolicy = policy;
  }

  private DockerGroupDeployment deployment;

  @org.springframework.beans.factory.annotation.Autowired
  void setDeployment(DockerGroupDeployment deployment) {
    this.deployment = deployment;
  }

  private final RepositoryRuntimeRegistry registry;
  private final DockerHostedService hosted;
  private final DockerProxyService proxy;
  private final DockerGroupService group;
  private final DockerRangeSupport rangeSupport;
  private final AccessDecisionService accessDecisionService;
  private final ForwardedHeaderPolicy forwardedHeaderPolicy;
  private final DockerPathParser parser = new DockerPathParser();
  private StagingService staging;

  @Autowired(required = false)
  public void setStagingService(StagingService staging) {
    this.staging = staging;
  }

  public DockerRegistryController(
      RepositoryRuntimeRegistry registry,
      DockerHostedService hosted,
      DockerProxyService proxy,
      DockerGroupService group,
      DockerRangeSupport rangeSupport,
      AccessDecisionService accessDecisionService,
      ForwardedHeaderPolicy forwardedHeaderPolicy) {
    this.registry = registry;
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
    this.rangeSupport = rangeSupport;
    this.accessDecisionService = accessDecisionService;
    this.forwardedHeaderPolicy = forwardedHeaderPolicy;
  }

  public ResponseEntity<?> get(
      HttpServletRequest request,
      int limit,
      String last,
      String artifactType) {
    return get(request, limit, last, artifactType, List.of());
  }

  @GetMapping({"", "/", "/**"})
  public ResponseEntity<?> get(
      HttpServletRequest request,
      @RequestParam(name = "n", required = false, defaultValue = "100") int limit,
      @RequestParam(name = "last", required = false) String last,
      @RequestParam(name = "artifactType", required = false) String artifactType,
      @RequestHeader(name = HttpHeaders.ACCEPT, required = false) List<String> accept) {
    DockerTarget target = target(request);
    if (target.path().kind() == DockerPath.Kind.BASE) {
      return registryBase();
    }
    RepositoryRuntime runtime = runtime(target, request);
    return switch (target.path().kind()) {
      case MANIFEST -> {
        ResponseEntity<?> staged = stagedManifest(request, runtime, target.path(), false);
        yield staged != null
            ? staged : stream(dispatchManifest(runtime, target.path(), false, accept), request, false);
      }
      case BLOB -> stream(dispatchBlob(runtime, target.path(), false), request, true);
      case UPLOAD_SESSION -> uploadStatus(request, runtime, target, target.path());
      case TAGS -> tagsJson(
          request, dispatchTags(request, runtime, target.path(), last, limit), limit);
      case CATALOG -> catalogJson(request, dispatchCatalog(runtime, last, limit), limit);
      case REFERRERS -> referrersJson(dispatchReferrers(runtime, target.path(), artifactType), artifactType);
      default -> throw new DockerProtocolException(
          DockerErrorCode.UNSUPPORTED, "unsupported Docker GET path", 405);
    };
  }

  public ResponseEntity<?> head(HttpServletRequest request) {
    return head(request, List.of());
  }

  @RequestMapping(value = {"", "/", "/**"}, method = RequestMethod.HEAD)
  public ResponseEntity<?> head(
      HttpServletRequest request,
      @RequestHeader(name = HttpHeaders.ACCEPT, required = false) List<String> accept) {
    DockerTarget target = target(request);
    if (target.path().kind() == DockerPath.Kind.BASE) {
      return registryBase();
    }
    RepositoryRuntime runtime = runtime(target, request);
    return switch (target.path().kind()) {
      case MANIFEST -> {
        ResponseEntity<?> staged = stagedManifest(request, runtime, target.path(), true);
        yield staged != null
            ? staged : stream(dispatchManifest(runtime, target.path(), true, accept), request, false);
      }
      case BLOB -> stream(dispatchBlob(runtime, target.path(), true), request, false);
      case UPLOAD_SESSION -> uploadStatus(request, runtime, target, target.path());
      default -> throw new DockerProtocolException(
          DockerErrorCode.UNSUPPORTED, "unsupported Docker HEAD path", 405);
    };
  }

  @PostMapping("/**")
  public ResponseEntity<?> post(
      HttpServletRequest request,
      @RequestParam(name = "mount", required = false) String mount,
      @RequestParam(name = "from", required = false) String from) {
    DockerTarget target = target(request);
    RepositoryRuntime runtime = runtime(target, request);
    DockerPath path = target.path();
    if (path.kind() != DockerPath.Kind.UPLOAD_START) {
      throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported Docker POST path", 405);
    }
    var route = deploymentRoute(request, runtime, path);
    MountSource source = mount == null || mount.isBlank() ? null
        : mountSource(route == null ? runtime : route.group(), target, path.imageName(), from);
    if (source != null) {
      ensureMountSourcePullAllowed(request, source.runtime(), source.imageName());
      requireOnline(source.runtime());
    }
    String sourceImage = source == null ? from : source.imageName();
    RepositoryRuntime sourceRuntime = source == null ? null : source.runtime();
    var status = route == null
        ? hosted.startUpload(runtime, path.imageName(), mount, sourceImage, sourceRuntime,
            userId(request), ClientAddress.from(request))
        : deployment.start(route, path.imageName(), mount, sourceImage, sourceRuntime, ClientAddress.from(request));
    if (status.mounted()) {
      return ResponseEntity.status(HttpStatus.CREATED)
          .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
          .header(DockerConstants.CONTENT_DIGEST_HEADER, status.mountedDigest().value())
          .header(HttpHeaders.LOCATION, blobLocation(request, runtime, target, path.imageName(), status.mountedDigest()))
          .build();
    }
    return uploadAccepted(request, runtime, target, path.imageName(), status);
  }

  @PatchMapping("/**")
  public ResponseEntity<?> patch(
      HttpServletRequest request,
      @RequestHeader(name = "Content-Range", required = false) String contentRange) throws IOException {
    DockerTarget target = target(request);
    RepositoryRuntime runtime = runtime(target, request);
    DockerPath path = target.path();
    if (path.kind() != DockerPath.Kind.UPLOAD_SESSION) {
      throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported Docker PATCH path", 405);
    }
    var status = hosted.appendUpload(
        uploadTarget(request, runtime, path), path.uploadUuid(), request.getInputStream(),
        request.getContentLengthLong(), contentRange);
    return uploadAccepted(request, runtime, target, path.imageName(), status);
  }

  @PutMapping("/**")
  public ResponseEntity<?> put(
      HttpServletRequest request,
      @RequestParam(name = "digest", required = false) String digest,
      @RequestParam(name = "tag", required = false) List<String> tags,
      @RequestHeader(name = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
      @RequestHeader(name = "Content-Range", required = false) String contentRange) throws IOException {
    DockerTarget target = target(request);
    RepositoryRuntime runtime = runtime(target, request);
    DockerPath path = target.path();
    if (path.kind() == DockerPath.Kind.MANIFEST) {
      String stagingSession = stagingSession(request);
      if (stagingSession != null) {
        if (staging == null) {
          throw new DockerProtocolException(
              DockerErrorCode.UNSUPPORTED, "Staging is unavailable", 503);
        }
        staging.putRequest(
            runtime, stagingSession, manifestPath(path), request,
            subject(request), ClientAddress.from(request));
        return ResponseEntity.status(HttpStatus.CREATED).build();
      }
      var route = deploymentRoute(request, runtime, path);
      DockerResponse response = route == null
          ? hosted.putManifest(runtime, path.imageName(), path.reference(), request.getInputStream(),
              contentType, tags, userId(request), ClientAddress.from(request))
          : deployment.publish(route, path, request.getInputStream(), contentType, tags, ClientAddress.from(request));
      response.withHeader(HttpHeaders.LOCATION, manifestLocation(request, runtime, target, path.imageName(), path.reference()));
      return stream(response, request, false);
    }
    if (path.kind() == DockerPath.Kind.UPLOAD_SESSION) {
      String stagingSession = stagingSession(request);
      if (stagingSession != null && staging == null) {
        throw new DockerProtocolException(
            DockerErrorCode.UNSUPPORTED, "Staging is unavailable", 503);
      }
      var result = hosted.completeUpload(
          uploadTarget(request, runtime, path),
          path.uploadUuid(),
          request.getInputStream(),
          request.getContentLengthLong(),
          contentRange,
          parseUploadDigest(digest),
          userId(request),
          ClientAddress.from(request));
      if (stagingSession != null && result.blobId() != null) {
        staging.stageDockerBlob(
            runtime, stagingSession, result.digest().value(), result.blobId(),
            subject(request), ClientAddress.from(request));
      }
      return ResponseEntity.status(HttpStatus.CREATED)
          .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
          .header(DockerConstants.CONTENT_DIGEST_HEADER, result.digest().value())
          .header(HttpHeaders.LOCATION, blobLocation(request, runtime, target, path.imageName(), result.digest()))
          .build();
    }
    throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported Docker PUT path", 405);
  }

  @DeleteMapping("/**")
  public ResponseEntity<?> delete(HttpServletRequest request) {
    DockerTarget target = target(request);
    RepositoryRuntime runtime = runtime(target, request);
    DockerPath path = target.path();
    if (path.kind() == DockerPath.Kind.MANIFEST) {
      String stagingSession = stagingSession(request);
      if (stagingSession != null) {
        if (staging == null) {
          throw new DockerProtocolException(
              DockerErrorCode.UNSUPPORTED, "Staging is unavailable", 503);
        }
        int deleted = staging.deleteRaw(
            runtime, stagingSession, manifestPath(path), subject(request),
            ClientAddress.from(request));
        return ResponseEntity.status(
            deleted == 0 ? HttpStatus.NOT_FOUND : HttpStatus.ACCEPTED).build();
      }
    }
    if (path.kind() == DockerPath.Kind.MANIFEST) {
      return stream(hosted.deleteManifest(runtime, path.imageName(), path.reference()), request, false);
    }
    if (path.kind() == DockerPath.Kind.UPLOAD_SESSION) {
      return stream(hosted.cancelUpload(uploadTarget(request, runtime, path), path.uploadUuid()), request, false);
    }
    if (path.kind() == DockerPath.Kind.BLOB) {
      return stream(hosted.deleteBlob(runtime, path.digest()), request, false);
    }
    throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported Docker DELETE path", 405);
  }

  private DockerGroupDeployment.Route deploymentRoute(
      HttpServletRequest request, RepositoryRuntime entry, DockerPath path) {
    if (!entry.isGroup()) return null;
    if (entry.dockerWritableMember() == null) {
      throw new DockerProtocolException(DockerErrorCode.UNSUPPORTED, "unsupported repository type", 405);
    }
    return deployment.resolve(entry, path,
        (AuthenticatedSubject) request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE));
  }

  private RepositoryRuntime uploadTarget(HttpServletRequest request, RepositoryRuntime entry, DockerPath path) {
    var route = deploymentRoute(request, entry, path);
    return route == null ? entry : route.writer();
  }

  private ResponseEntity<Void> registryBase() {
    return ResponseEntity.ok()
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .build();
  }

  private DockerResponse dispatchManifest(
      RepositoryRuntime runtime, DockerPath path, boolean headOnly, List<String> accept) {
    if (accept == null || accept.isEmpty()) {
      return switch (runtime.type()) {
        case HOSTED -> hosted.getManifest(runtime, path.imageName(), path.reference(), headOnly);
        case PROXY -> proxy.getManifest(runtime, path.imageName(), path.reference(), headOnly);
        case GROUP -> group.getManifest(runtime, path.imageName(), path.reference(), headOnly);
      };
    }
    return switch (runtime.type()) {
      case HOSTED -> hosted.getManifest(runtime, path.imageName(), path.reference(), headOnly, accept);
      case PROXY -> proxy.getManifest(runtime, path.imageName(), path.reference(), headOnly, accept);
      case GROUP -> group.getManifest(runtime, path.imageName(), path.reference(), headOnly, accept);
    };
  }

  private DockerResponse dispatchBlob(RepositoryRuntime runtime, DockerPath path, boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.getBlob(runtime, path.imageName(), path.digest(), headOnly);
      case PROXY -> proxy.getBlob(runtime, path.imageName(), path.digest(), headOnly);
      case GROUP -> group.getBlob(runtime, path.imageName(), path.digest(), headOnly);
    };
  }

  private DockerTagList dispatchTags(
      HttpServletRequest request,
      RepositoryRuntime runtime,
      DockerPath path,
      String last,
      int limit) {
    DockerTagList live = switch (runtime.type()) {
      case HOSTED -> hosted.tags(runtime, path.imageName(), last, limit);
      case PROXY -> proxy.tags(runtime, path.imageName(), last, limit);
      case GROUP -> group.tags(runtime, path.imageName(), last, limit);
    };
    if (staging == null || !staged(request)) {
      return live;
    }
    java.util.TreeSet<String> merged = new java.util.TreeSet<>(live.tags());
    merged.addAll(staging.stagedDockerTags(
        runtime, stagingSession(request), path.imageName(), subject(request)));
    int bounded = Math.max(1, limit);
    List<String> page = merged.stream()
        .filter(tag -> last == null || last.isBlank() || tag.compareTo(last) > 0)
        .limit(bounded + 1L)
        .toList();
    boolean hasNext = page.size() > bounded;
    return new DockerTagList(
        path.imageName(), page.stream().limit(bounded).toList(), hasNext);
  }

  private DockerCatalogList dispatchCatalog(RepositoryRuntime runtime, String last, int limit) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.catalog(runtime, last, limit);
      case PROXY -> proxy.catalog(runtime, last, limit);
      case GROUP -> group.catalog(runtime, last, limit);
    };
  }

  private Map<String, Object> dispatchReferrers(
      RepositoryRuntime runtime, DockerPath path, String artifactType) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.referrers(runtime, path.digest(), artifactType);
      case PROXY -> proxy.referrers(runtime, path.imageName(), path.digest(), artifactType);
      case GROUP -> group.referrers(runtime, path.imageName(), path.digest(), artifactType);
    };
  }

  private ResponseEntity<?> uploadStatus(
      HttpServletRequest request, RepositoryRuntime runtime, DockerTarget target, DockerPath path) {
    var route = deploymentRoute(request, runtime, path);
    var status = route == null ? hosted.uploadStatus(runtime, path.uploadUuid()) : deployment.uploadStatus(route);
    return ResponseEntity.status(HttpStatus.NO_CONTENT)
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .header(HttpHeaders.LOCATION, uploadLocation(request, runtime, target, path.imageName(), path.uploadUuid()))
        .header("Range", status.rangeHeader())
        .header(DockerConstants.UPLOAD_UUID_HEADER, path.uploadUuid())
        .build();
  }

  private ResponseEntity<InputStreamResource> stream(
      DockerResponse response,
      HttpServletRequest request,
      boolean ranges) {
    if (ranges) {
      response = rangeSupport.apply(request, response);
    }
    HttpHeaders headers = headers(response);
    if (!response.hasBody()) {
      return ResponseEntity.status(response.status()).headers(headers).body(null);
    }
    var body = response.body();
    if (ranges && downloadOffload != null && downloadOffload.tryHandoff(request, response.status(), headers, body)) {
      return ResponseEntity.status(response.status()).headers(headers).body(null);
    }
    return ResponseEntity.status(response.status()).headers(headers).body(new InputStreamResource(body));
  }

  private ResponseEntity<Map<String, Object>> json(Map<String, Object> body, String linkHeader) {
    ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .contentType(MediaType.APPLICATION_JSON);
    if (linkHeader != null) {
      builder.header(HttpHeaders.LINK, linkHeader);
    }
    return builder.body(body);
  }

  private ResponseEntity<Map<String, Object>> tagsJson(
      HttpServletRequest request, DockerTagList tags, int limit) {
    String linkHeader = tags.hasNext() && tags.tags() != null && !tags.tags().isEmpty()
        ? linkHeader(request, limit, tags.tags().get(tags.tags().size() - 1))
        : null;
    return json(tags.body(), linkHeader);
  }

  private ResponseEntity<Map<String, Object>> catalogJson(
      HttpServletRequest request, DockerCatalogList catalog, int limit) {
    String linkHeader = catalog.hasNext() && catalog.repositories() != null && !catalog.repositories().isEmpty()
        ? linkHeader(request, limit, catalog.repositories().get(catalog.repositories().size() - 1))
        : null;
    return json(catalog.body(), linkHeader);
  }

  private ResponseEntity<Map<String, Object>> referrersJson(
      Map<String, Object> body, String artifactType) {
    ResponseEntity.BodyBuilder builder = ResponseEntity.ok()
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .contentType(MediaType.parseMediaType(DockerConstants.MEDIA_TYPE_OCI_INDEX));
    if (artifactType != null && !artifactType.isBlank()) {
      builder.header(DockerConstants.OCI_FILTERS_APPLIED_HEADER, "artifactType");
    }
    return builder.body(body);
  }

  private ResponseEntity<?> uploadAccepted(
      HttpServletRequest request,
      RepositoryRuntime runtime,
      DockerTarget target,
      String imageName,
      DockerUploadService.UploadStatus status) {
    return ResponseEntity.status(HttpStatus.ACCEPTED)
        .header(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION)
        .header(HttpHeaders.LOCATION, uploadLocation(request, runtime, target, imageName, status.uuid()))
        .header("Range", status.rangeHeader())
        .header(DockerConstants.UPLOAD_UUID_HEADER, status.uuid())
        .build();
  }

  private HttpHeaders headers(DockerResponse response) {
    HttpHeaders headers = new HttpHeaders();
    headers.add(DockerConstants.API_VERSION_HEADER, DockerConstants.API_VERSION);
    if (response.contentType() != null) {
      try {
        headers.setContentType(MediaType.parseMediaType(response.contentType()));
      } catch (RuntimeException e) {
        headers.add(HttpHeaders.CONTENT_TYPE, response.contentType());
      }
    }
    if (response.contentLength() >= 0) {
      headers.setContentLength(response.contentLength());
    }
    response.headers().forEach(headers::add);
    return headers;
  }

  private DockerTarget target(HttpServletRequest request) {
    String uri = stripContextPath(request);
    if (uri.equals("/v2") || uri.equals("/v2/")) {
      return new DockerTarget(connectorRepositoryOrNull(request), parser.parse(""), connectorRepositoryOrNull(request) != null);
    }
    if (!uri.startsWith("/v2/")) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "not a Docker Registry V2 path");
    }
    String raw = uri.substring("/v2/".length());
    String connectorRepository = connectorRepositoryOrNull(request);
    if (connectorRepository != null) {
      return new DockerTarget(connectorRepository, parser.parse(raw), true);
    }
    int slash = raw.indexOf('/');
    if (slash <= 0) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "Docker repository route is missing");
    }
    String repository = decode(raw.substring(0, slash));
    return new DockerTarget(repository, parser.parse(raw.substring(slash + 1)), false);
  }

  private RepositoryRuntime runtime(DockerTarget target, HttpServletRequest request) {
    if (target.repository() == null || target.repository().isBlank()) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "Docker repository route is missing");
    }
    RepositoryRuntime runtime = registry.resolve(target.repository())
        .orElseThrow(() -> new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, target.repository()));
    if (runtime.format() != RepositoryFormat.DOCKER) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, target.repository());
    }
    requireOnline(runtime);
    if (routingPolicy != null && ("GET".equals(request.getMethod()) || "HEAD".equals(request.getMethod()))) {
      // The target parser has already decoded segments and normalized digest identities.
      // Match that same resource, including connector routes without a repository prefix.
      DockerPath parsed = target.path();
      String path = "/v2/" + switch (parsed.kind()) {
        case BASE -> "";
        case CATALOG -> "_catalog";
        case MANIFEST -> parsed.imageName() + "/manifests/" + parsed.reference();
        case BLOB -> parsed.imageName() + "/blobs/" + parsed.digest().value();
        case REFERRERS -> parsed.imageName() + "/referrers/" + parsed.digest().value();
        case TAGS -> parsed.imageName() + "/tags/list";
        case UPLOAD_START -> parsed.imageName() + "/blobs/uploads";
        case UPLOAD_SESSION -> parsed.imageName() + "/blobs/uploads/" + parsed.uploadUuid();
      };
      runtime = routingPolicy.prepareCanonical(runtime, path, request);
    }
    return runtime;
  }

  private ResponseEntity<?> stagedManifest(
      HttpServletRequest request, RepositoryRuntime runtime, DockerPath path, boolean headOnly) {
    if (staging == null || !staged(request)) {
      return null;
    }
    java.util.Optional<StagingService.StagedContent> content = staging.findStagedContent(
        runtime, stagingSession(request), manifestPath(path), subject(request));
    if (content.isEmpty()) {
      return null;
    }
    StagingService.StagedContent staged = content.get();
    if (staged.item().action().equals(com.github.klboke.kkrepo.persistence.jdbc.api.StagingDao.ITEM_DELETE)) {
      return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
    }
    byte[] body = staging.readStagedBody(staged.blob());
    HttpHeaders headers = new HttpHeaders();
    String contentType = staged.item().contentType() == null
        ? "application/vnd.oci.image.manifest.v1+json" : staged.item().contentType();
    headers.setContentType(MediaType.parseMediaType(contentType));
    headers.set("Docker-Content-Digest", "sha256:" + staged.blob().sha256());
    headers.setETag("\"sha256:" + staged.blob().sha256() + "\"");
    headers.setContentLength(body.length);
    return headOnly
        ? ResponseEntity.status(HttpStatus.OK).headers(headers).build()
        : ResponseEntity.status(HttpStatus.OK).headers(headers).body(body);
  }

  private static boolean staged(HttpServletRequest request) {
    return stagingSession(request) != null;
  }

  /**
   * Every selector (header, query parameter, credential binding) must route before the live
   * writer. A contradictory selector is a protocol error, never a silent live publication.
   */
  private static String stagingSession(HttpServletRequest request) {
    try {
      return StagingSelector.resolve(request);
    } catch (org.springframework.web.server.ResponseStatusException selectorError) {
      throw new DockerProtocolException(
          DockerErrorCode.UNSUPPORTED,
          selectorError.getReason() == null ? "Invalid staging session" : selectorError.getReason(),
          selectorError.getStatusCode().value());
    }
  }

  private static String manifestPath(DockerPath path) {
    return "manifest/" + path.imageName() + "/" + path.reference();
  }

  private static com.github.klboke.kkrepo.auth.PermissionSubject subject(
      HttpServletRequest request) {
    Object value = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return value instanceof AuthenticatedSubject authenticated
        ? authenticated.permissionSubject() : null;
  }

  private static void requireOnline(RepositoryRuntime runtime) {
    if (!runtime.online()) {
      throw new DockerProtocolException(DockerErrorCode.UNAVAILABLE, "Repository is offline");
    }
  }

  private static String userId(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return subject instanceof AuthenticatedSubject authenticated ? authenticated.userId() : "anonymous";
  }

  private void ensureMountSourcePullAllowed(
      HttpServletRequest request, RepositoryRuntime runtime, String sourceImage) {
    if (accessDecisionService == null) {
      return;
    }
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (!(subject instanceof AuthenticatedSubject authenticated)) {
      throw new DockerProtocolException(DockerErrorCode.DENIED, "source pull permission is required for blob mount", 403);
    }
    if (!accessDecisionService.decide(
        authenticated.permissionSubject(),
        new RepositoryPermission(runtime.name(), RepositoryFormat.DOCKER, sourceImage, PermissionAction.READ))
        .allowed()) {
      throw new DockerProtocolException(DockerErrorCode.DENIED, "source pull permission is required for blob mount", 403);
    }
  }

  private MountSource mountSource(
      RepositoryRuntime targetRuntime,
      DockerTarget target,
      String targetImage,
      String from) {
    String sourceImage = from == null || from.isBlank() ? targetImage : from;
    RepositoryRuntime sourceRuntime = targetRuntime;
    if (!target.connectorRoute() && from != null && !from.isBlank()) {
      int slash = from.indexOf('/');
      if (slash > 0) {
        String candidateRepository = from.substring(0, slash);
        var resolved = candidateRepository.equals(targetRuntime.name())
            ? java.util.Optional.of(targetRuntime) : registry.resolve(candidateRepository);
        if (resolved.isPresent() && resolved.get().format() == RepositoryFormat.DOCKER) {
          sourceRuntime = resolved.get();
          sourceImage = from.substring(slash + 1);
          if (sourceImage.isBlank()) {
            sourceImage = targetImage;
          }
        }
      }
    }
    return new MountSource(sourceRuntime, sourceImage);
  }

  private static String connectorRepositoryOrNull(HttpServletRequest request) {
    Object repository = request.getAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE);
    if (repository instanceof String value && !value.isBlank()) {
      return value;
    }
    return null;
  }

  private static DockerDigest parseUploadDigest(String digest) {
    try {
      return DockerDigest.parse(digest);
    } catch (DockerProtocolException e) {
      if (e.code() == DockerErrorCode.DIGEST_INVALID) {
        throw new DockerProtocolException(e.code(), e.getMessage(), 400);
      }
      throw e;
    }
  }

  private String uploadLocation(
      HttpServletRequest request, RepositoryRuntime runtime, DockerTarget target, String imageName, String uuid) {
    return registryBaseUrl(request, runtime, target) + registryPath(target, imageName, "blobs/uploads/" + uuid);
  }

  private String blobLocation(
      HttpServletRequest request,
      RepositoryRuntime runtime,
      DockerTarget target,
      String imageName,
      DockerDigest digest) {
    return registryBaseUrl(request, runtime, target) + registryPath(target, imageName, "blobs/" + digest.value());
  }

  private String manifestLocation(
      HttpServletRequest request,
      RepositoryRuntime runtime,
      DockerTarget target,
      String imageName,
      String reference) {
    return registryBaseUrl(request, runtime, target) + registryPath(target, imageName, "manifests/" + reference);
  }

  private static String registryPath(DockerTarget target, String imageName, String suffix) {
    String prefix = target.connectorRoute() ? "/v2/" : "/v2/" + target.repository() + "/";
    return prefix + imageName + "/" + suffix;
  }

  private String registryBaseUrl(
      HttpServletRequest request, RepositoryRuntime runtime, DockerTarget target) {
    if (target.connectorRoute()
        && runtime.dockerConnectorPublicUrl() != null
        && !runtime.dockerConnectorPublicUrl().isBlank()) {
      return trimTrailingSlash(runtime.dockerConnectorPublicUrl());
    }
    return forwardedHeaderPolicy.serverBaseUrl(request);
  }

  private static String stripContextPath(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String contextPath = request.getContextPath();
    if (contextPath != null && !contextPath.isBlank() && uri.startsWith(contextPath)) {
      return uri.substring(contextPath.length());
    }
    return uri;
  }

  private static String trimTrailingSlash(String value) {
    String trimmed = value.trim();
    while (trimmed.endsWith("/")) {
      trimmed = trimmed.substring(0, trimmed.length() - 1);
    }
    return trimmed;
  }

  private static String decode(String value) {
    try {
      return UriPathDecoder.decodeSegment(value);
    } catch (IllegalArgumentException e) {
      throw new DockerProtocolException(DockerErrorCode.NAME_INVALID, "Invalid repository URI path");
    }
  }

  private String linkHeader(HttpServletRequest request, int limit, String nextLast) {
    String uri = stripContextPath(request);
    String query = request.getQueryString();
    StringBuilder target = new StringBuilder(uri);
    String separator = "?";
    if (query != null && !query.isBlank()) {
      for (String part : query.split("&")) {
        if (part.isBlank() || part.startsWith("n=") || part.startsWith("last=")) {
          continue;
        }
        target.append(separator).append(part);
        separator = "&";
      }
    }
    target.append(separator).append("n=").append(Math.max(1, Math.min(limit, 1000)));
    target.append("&last=").append(URLEncoder.encode(nextLast, StandardCharsets.UTF_8));
    return "<" + target + ">; rel=\"next\"";
  }

  private record DockerTarget(String repository, DockerPath path, boolean connectorRoute) {
  }

  private record MountSource(RepositoryRuntime runtime, String imageName) {
  }
}
