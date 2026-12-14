package com.github.klboke.kkrepo.server.routing.builtin;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPath;
import com.github.klboke.kkrepo.protocol.maven.path.MavenPathParser;
import com.github.klboke.kkrepo.server.alpine.AlpineService;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyExceptions;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyMultipartReader;
import com.github.klboke.kkrepo.server.ansible.AnsibleGalaxyService;
import com.github.klboke.kkrepo.server.apt.AptService;
import com.github.klboke.kkrepo.server.conan.ConanService;
import com.github.klboke.kkrepo.server.conda.CondaService;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import com.github.klboke.kkrepo.server.maven.MavenGroupService;
import com.github.klboke.kkrepo.server.maven.MavenHostedService;
import com.github.klboke.kkrepo.server.maven.MavenProxyService;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * Compatibility catch-all for protocol paths not yet owned by a focused route handler.
 *
 * <p>The dispatcher supplies one immutable repository runtime snapshot. New routes should be
 * implemented as focused handlers so this class can shrink as protocol runtimes move to their
 * owning modules.
 */
@Component
public class BuiltinRepositoryProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      Arrays.stream(RepositoryFormat.values())
          .filter(format -> switch (format) {
            case RAW, NUGET, RUBYGEMS, HUGGINGFACE, HELM, YUM, PYPI, GITLFS, OHPM,
                NPM, CARGO, PUB, COMPOSER, GO, TERRAFORM, SWIFT -> false;
            default -> true;
          })
          .flatMap(format -> RepositoryProtocolRoute.forFormat(format, 1_000).stream())
          .toList();

  private final MavenHostedService hosted;
  private final MavenProxyService proxy;
  private final MavenGroupService group;
  private AnsibleGalaxyService ansible;
  private AnsibleGalaxyMultipartReader ansibleMultipart;
  private CondaService conda;
  private ConanService conan;
  private AptService apt;
  private AlpineService alpine;
  private RService r;
  private final RepositoryRouteSupport http;
  private final MavenPathParser parser = new MavenPathParser();

  @Autowired(required = false)
  public void setAnsibleGalaxyService(AnsibleGalaxyService ansible) {
    this.ansible = ansible;
  }

  @Autowired(required = false)
  public void setAnsibleGalaxyMultipartReader(AnsibleGalaxyMultipartReader ansibleMultipart) {
    this.ansibleMultipart = ansibleMultipart;
  }

  @Autowired(required = false)
  public void setCondaService(CondaService conda) {
    this.conda = conda;
  }

  @Autowired(required = false)
  public void setConanService(ConanService conan) {
    this.conan = conan;
  }

  @Autowired(required = false)
  public void setAptService(AptService apt) {
    this.apt = apt;
  }

  @Autowired(required = false)
  public void setAlpineService(AlpineService alpine) {
    this.alpine = alpine;
  }

  @Autowired(required = false)
  public void setRService(RService r) {
    this.r = r;
  }

  @Autowired
  public BuiltinRepositoryProtocolHandler(
      MavenHostedService hosted, MavenProxyService proxy, MavenGroupService group,
      RepositoryRouteSupport http) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest request)
      throws IOException, ServletException {
    return switch (request.method().name()) {
      case "GET" -> get(request.runtime(), request.repositoryName(), request.servletRequest());
      case "HEAD" -> head(request.runtime(), request.repositoryName(), request.servletRequest());
      case "PUT" -> put(
          request.runtime(), request.repositoryName(), request.servletRequest(), request.contentType());
      case "DELETE" -> delete(
          request.runtime(), request.repositoryName(), request.servletRequest());
      case "POST" -> post(
          request.runtime(), request.repositoryName(), request.servletRequest());
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          "Unsupported repository HTTP method: " + request.method());
    };
  }

  private ResponseEntity<StreamingResponseBody> get(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    return serveBody(runtime, name, request, false);
  }

  private ResponseEntity<Void> head(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (runtime.format() == RepositoryFormat.ANSIBLEGALAXY) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = ansible().get(
          runtime, raw, request.getQueryString(), http.repositoryBaseUrl(request, runtime.name()),
          true, http.requestUserId(request));
      return http.toHeadResponse(response, request);
    }
    if (runtime.format() == RepositoryFormat.CONDA) {
      String raw = http.extractRepositoryPath(name, request, true);
      return http.toHeadResponse(conda().get(runtime, raw, true), request);
    }
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      return http.toHeadResponse(conan().get(
          runtime, raw, request.getQueryString(), true, requestAuthenticatedSubject(request)),
          request);
    }
    if (runtime.format() == RepositoryFormat.APT) {
      String raw = http.extractRepositoryPath(name, request, true);
      return http.toHeadResponse(apt().get(runtime, raw, true), request);
    }
    if (runtime.format() == RepositoryFormat.ALPINE) {
      return http.toHeadResponse(dispatchAlpineGet(runtime, name, request, true), request);
    }
    if (runtime.format() == RepositoryFormat.R) {
      return http.toHeadResponse(dispatchRGet(runtime, name, request, true), request);
    }
    var dir = http.detectDirectory(name, request);
    if (dir != null) {
      RepositoryResponse resp = dir.needsRedirect()
          ? http.badRepositoryPath(true)
          : mavenRepositoryInfo(runtime, request, true);
      return http.toHeadResponse(resp, request);
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = dispatchGet(rp, true);
    return http.toHeadResponse(resp, request);
  }

  private ResponseEntity<?> put(
      RepositoryRuntime runtime,
      String name,
      HttpServletRequest request,
      String contentType)
      throws IOException, ServletException {
    String userId = http.requestUserId(request);
    if (runtime.format() == RepositoryFormat.ANSIBLEGALAXY) {
      String raw = http.extractRepositoryPath(name, request, true);
      if (request.getQueryString() != null && !request.getQueryString().isBlank()) {
        throw new AnsibleGalaxyExceptions.BadRequest(
            "Query parameters are not valid for Galaxy artifact upload");
      }
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = ansible().putArtifact(
            runtime, raw, body, userId, ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.CONDA) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = conda().put(
            runtime, raw, body, contentType, userId, ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = conan().put(
            runtime,
            raw,
            body,
            request.getContentLengthLong(),
            contentType,
            request.getHeader("X-Checksum-Sha1"),
            request.getHeader("X-Checksum-Deploy") != null,
            requestAuthenticatedSubject(request),
            ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.APT) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = apt().put(runtime, raw, body, contentType, userId, ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status())
          .header(HttpHeaders.LOCATION, response.headers().get(HttpHeaders.LOCATION))
          .build();
    }
    if (runtime.format() == RepositoryFormat.ALPINE) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = alpine().put(runtime, raw, body, contentType, userId, ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status())
          .header(HttpHeaders.LOCATION, response.headers().get(HttpHeaders.LOCATION))
          .build();
    }
    if (runtime.format() == RepositoryFormat.R) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response;
      try (InputStream body = request.getInputStream()) {
        response = r().put(runtime, raw, body, contentType, userId, ClientAddress.from(request));
      }
      return ResponseEntity.status(response.status())
          .header(HttpHeaders.LOCATION, response.headers().get(HttpHeaders.LOCATION))
          .build();
    }
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.MethodNotAllowed("PUT is not supported for " + runtime.format() + " repositories");
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp;
    try (InputStream body = request.getInputStream()) {
      resp = hosted.put(rp.runtime(), rp.path(), body, contentType,
          userId, ClientAddress.from(request));
    }
    return ResponseEntity.status(resp.status()).build();
  }

  private ResponseEntity<?> delete(
      RepositoryRuntime runtime, String name, HttpServletRequest request) throws IOException {
    if (runtime.format() == RepositoryFormat.ANSIBLEGALAXY) {
      throw new AnsibleGalaxyExceptions.MethodNotAllowed(
          "Ansible Galaxy client repository paths do not support DELETE");
    }
    if (runtime.format() == RepositoryFormat.CONDA) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conda().delete(runtime, raw);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conan().delete(runtime, raw);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.APT) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = apt().delete(runtime, raw, "repository-content-delete", true);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.ALPINE) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = alpine().delete(
          runtime, raw, "repository-content-delete", true);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() == RepositoryFormat.R) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = r().delete(runtime, raw, "repository-content-delete", true);
      return ResponseEntity.status(response.status()).build();
    }
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.MethodNotAllowed("DELETE is not supported for " + runtime.format() + " repositories");
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = hosted.delete(rp.runtime(), rp.path());
    return ResponseEntity.status(resp.status()).build();
  }

  private ResponseEntity<?> post(
      RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (runtime.format() == RepositoryFormat.APT) {
      if (!runtime.isHosted()) {
        throw new RepositoryExceptions.MethodNotAllowed("APT upload is only valid on hosted repositories");
      }
      String raw = http.extractRepositoryPath(name, request, true);
      if (!raw.isBlank()) {
        throw new RepositoryExceptions.MethodNotAllowed("APT multipart upload is only valid at repository root");
      }
      if (!http.isMultipart(request.getContentType())) {
        throw new RepositoryExceptions.BadRequestException("APT upload requires multipart/form-data");
      }
      try {
        if (!http.hasMultipartBoundary(request.getContentType())) {
          try (InputStream body = request.getInputStream()) {
            AptService.PublishedPackage published = apt().publish(
                runtime,
                null,
                body,
                null,
                null,
                http.requestUserId(request),
                ClientAddress.from(request));
            return aptUploadResponse(published);
          }
        }
        Part part = aptPackagePart(request);
        Map<String, String> fields = http.multipartFields(request);
        try (InputStream body = part.getInputStream()) {
          AptService.PublishedPackage published = apt().publish(
              runtime,
              part.getSubmittedFileName(),
              body,
              firstNonBlank(fields.get("apt.distribution"), fields.get("distribution")),
              firstNonBlank(fields.get("apt.component"), fields.get("component")),
              http.requestUserId(request),
              ClientAddress.from(request));
          return aptUploadResponse(published);
        }
      } catch (IOException e) {
        throw new RepositoryExceptions.BadRequestException("Unable to read APT multipart upload", e);
      }
    }
    if (runtime.format() == RepositoryFormat.ALPINE) {
      if (!runtime.isHosted()) {
        throw new RepositoryExceptions.MethodNotAllowed(
            "Alpine upload is only valid on hosted repositories");
      }
      String raw = http.extractRepositoryPath(name, request, true);
      if (!raw.isBlank()) {
        throw new RepositoryExceptions.MethodNotAllowed(
            "Alpine multipart upload is only valid at repository root");
      }
      if (!http.isMultipart(request.getContentType())) {
        throw new RepositoryExceptions.BadRequestException(
            "Alpine upload requires multipart/form-data");
      }
      try {
        Part part = alpinePackagePart(request);
        Map<String, String> fields = http.multipartFields(request);
        try (InputStream body = part.getInputStream()) {
          AlpineService.PublishedPackage published = alpine().publish(
              runtime,
              firstNonBlank(fields.get("alpine.distribution"), fields.get("distribution")),
              firstNonBlank(fields.get("alpine.channel"), fields.get("channel")),
              firstNonBlank(
                  fields.get("alpine.repositoryArchitecture"), fields.get("architecture")),
              part.getSubmittedFileName(),
              body,
              http.requestUserId(request),
              ClientAddress.from(request));
          return alpineUploadResponse(published);
        }
      } catch (IOException error) {
        throw new RepositoryExceptions.BadRequestException(
            "Unable to read Alpine multipart upload", error);
      }
    }
    if (runtime.format() == RepositoryFormat.ANSIBLEGALAXY) {
      if (!runtime.isHosted()) {
        throw new AnsibleGalaxyExceptions.NotFound(
            "Ansible Galaxy resource was not found");
      }
      if (!http.isMultipart(request.getContentType())) {
        throw new AnsibleGalaxyExceptions.UnsupportedMediaType(
            "Ansible collection publish requires multipart/form-data");
      }
      String raw = http.extractRepositoryPath(name, request, true);
      ansible().validatePublishRequest(runtime, raw, request.getQueryString());
      try (AnsibleGalaxyMultipartReader.Upload upload = ansibleMultipart().read(request);
           InputStream body = upload.openStream()) {
        RepositoryResponse response = ansible().publish(
            runtime,
            raw,
            request.getQueryString(),
            http.repositoryBaseUrl(request, runtime.name()),
            body,
            upload.filename(),
            upload.sha256(),
            http.requestUserId(request),
            ClientAddress.from(request),
            false);
        return http.toByteArrayResponse(response);
      } catch (IOException e) {
        throw new AnsibleGalaxyExceptions.BadRequest(
            "Unable to read Ansible collection multipart artifact", e);
      }
    }
    throw new RepositoryExceptions.MethodNotAllowed("POST is not supported for " + runtime.format() + " repositories");
  }

  private ResponseEntity<StreamingResponseBody> serveBody(
      RepositoryRuntime runtime, String name, HttpServletRequest request, boolean headOnly) {
    if (runtime.format() == RepositoryFormat.ANSIBLEGALAXY) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = ansible().get(
          runtime, raw, request.getQueryString(), http.repositoryBaseUrl(request, runtime.name()),
          headOnly, http.requestUserId(request));
      return http.toStreamingResponse(response, request, !headOnly
          && "application/octet-stream".equalsIgnoreCase(response.contentType()));
    }
    if (runtime.format() == RepositoryFormat.CONDA) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conda().get(runtime, raw, headOnly);
      boolean packageResponse = !headOnly
          && (raw.endsWith(".conda") || raw.endsWith(".tar.bz2"));
      return http.toStreamingResponse(response, request, packageResponse);
    }
    if (runtime.format() == RepositoryFormat.CONAN) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = conan().get(
          runtime,
          raw,
          request.getQueryString(),
          headOnly,
          requestAuthenticatedSubject(request));
      boolean packageResponse = !headOnly
          && (raw.endsWith("/conan_package.tgz")
              || raw.endsWith("/conan_package.txz")
              || raw.endsWith("/conan_package.tzst"));
      return http.toStreamingResponse(response, request, packageResponse);
    }
    if (runtime.format() == RepositoryFormat.APT) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = apt().get(runtime, raw, headOnly);
      return http.toStreamingResponse(response, request, !headOnly && raw.endsWith(".deb"));
    }
    if (runtime.format() == RepositoryFormat.ALPINE) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = dispatchAlpineGet(runtime, name, request, headOnly);
      return http.toStreamingResponse(response, request, !headOnly && raw.endsWith(".apk"));
    }
    if (runtime.format() == RepositoryFormat.R) {
      String raw = http.extractRepositoryPath(name, request, true);
      RepositoryResponse response = dispatchRGet(runtime, name, request, headOnly);
      return http.toStreamingResponse(response, request, !headOnly && raw.endsWith(".tar.gz"));
    }
    var dir = http.detectDirectory(name, request);
    if (dir != null) {
      if (dir.needsRedirect()) {
        return http.toStreamingResponse(http.badRepositoryPath(headOnly), request, false);
      }
      return http.toStreamingResponse(mavenRepositoryInfo(runtime, request, headOnly), request, false);
    }
    RuntimeAndPath rp = resolve(runtime, name, request);
    RepositoryResponse resp = dispatchGet(rp, headOnly);
    return http.toStreamingResponse(resp, request, !headOnly && !parser.isRepositoryMetadata(rp.path()));
  }

  private RepositoryResponse dispatchGet(RuntimeAndPath rp, boolean headOnly) {
    return switch (rp.runtime().type()) {
      case HOSTED -> hosted.get(rp.runtime(), rp.path(), headOnly);
      case PROXY -> proxy.get(rp.runtime(), rp.path(), headOnly);
      case GROUP -> group.get(rp.runtime(), rp.path(), headOnly);
    };
  }

  private RepositoryResponse dispatchAlpineGet(
      RepositoryRuntime runtime,
      String name,
      HttpServletRequest request,
      boolean headOnly) {
    var directory = http.detectDirectory(name, request);
    if (directory != null && directory.path().isEmpty()) {
      return directory.needsRedirect()
          ? http.badRepositoryPath(headOnly)
          : http.repositoryInfo(runtime, request, "alpine", headOnly);
    }
    String raw = http.extractRepositoryPath(name, request, true);
    return alpine().get(runtime, raw, headOnly);
  }

  private RepositoryResponse dispatchRGet(
      RepositoryRuntime runtime,
      String name,
      HttpServletRequest request,
      boolean headOnly) {
    var directory = http.detectDirectory(name, request);
    if (directory != null && directory.path().isEmpty()) {
      return directory.needsRedirect()
          ? http.badRepositoryPath(headOnly)
          : http.repositoryInfo(runtime, request, "r", headOnly);
    }
    return r().get(runtime, http.extractRepositoryPath(name, request, true), headOnly);
  }

  private RuntimeAndPath resolve(RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (runtime.format() != RepositoryFormat.MAVEN2) {
      throw new RepositoryExceptions.NotFoundException("Repository is not Maven format: " + name);
    }
    String raw = extractMavenPath(name, request);
    MavenPath path = parser.parsePath(raw);
    return new RuntimeAndPath(runtime, path);
  }

  private AnsibleGalaxyService ansible() {
    if (ansible == null) {
      throw new IllegalStateException("Ansible Galaxy repository service is unavailable");
    }
    return ansible;
  }

  private AnsibleGalaxyMultipartReader ansibleMultipart() {
    if (ansibleMultipart == null) {
      throw new IllegalStateException("Ansible Galaxy multipart reader is unavailable");
    }
    return ansibleMultipart;
  }

  private CondaService conda() {
    if (conda == null) {
      throw new IllegalStateException("Conda repository service is unavailable");
    }
    return conda;
  }

  private ConanService conan() {
    if (conan == null) {
      throw new IllegalStateException("Conan repository service is unavailable");
    }
    return conan;
  }

  private AptService apt() {
    if (apt == null) {
      throw new IllegalStateException("APT repository service is unavailable");
    }
    return apt;
  }

  private AlpineService alpine() {
    if (alpine == null) {
      throw new IllegalStateException("Alpine repository service is unavailable");
    }
    return alpine;
  }

  private RService r() {
    if (r == null) {
      throw new IllegalStateException("R repository service is unavailable");
    }
    return r;
  }

  private RepositoryResponse mavenRepositoryInfo(
      RepositoryRuntime runtime,
      HttpServletRequest request,
      boolean headOnly) {
    return http.repositoryInfo(runtime, request, "maven2", headOnly);
  }

  private AuthenticatedSubject requestAuthenticatedSubject(HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return subject instanceof AuthenticatedSubject authenticated ? authenticated : null;
  }

  private String extractMavenPath(String name, HttpServletRequest request) {
    String uri = request.getRequestURI();
    String prefix = RepositoryUrlPrefix.path(request) + name + "/";
    int idx = uri.indexOf(prefix);
    if (idx < 0) {
      throw new RepositoryExceptions.NotFoundException("Bad maven URL: " + uri);
    }
    String rest = uri.substring(idx + prefix.length());
    if (rest.isEmpty()) {
      throw new RepositoryExceptions.NotFoundException("Missing path");
    }
    return rest;
  }

  private record RuntimeAndPath(RepositoryRuntime runtime, MavenPath path) {}

  private static Part aptPackagePart(HttpServletRequest request) {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0) continue;
        boolean namedPackage = "apt.asset".equals(part.getName())
            || "asset".equals(part.getName()) || "file".equals(part.getName());
        boolean hasFilename = part.getSubmittedFileName() != null
            && !part.getSubmittedFileName().isBlank();
        if (namedPackage && hasFilename) return part;
        if (firstFile == null && hasFilename) firstFile = part;
      }
      if (firstFile != null) return firstFile;
      throw new RepositoryExceptions.BadRequestException(
          "APT multipart upload requires a .deb file part");
    } catch (IOException | ServletException error) {
      throw new RepositoryExceptions.BadRequestException("Invalid APT multipart upload", error);
    }
  }

  private static Part alpinePackagePart(HttpServletRequest request) {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0) continue;
        boolean namedPackage = "alpine.asset".equals(part.getName())
            || "asset".equals(part.getName()) || "file".equals(part.getName());
        boolean hasFilename = part.getSubmittedFileName() != null
            && !part.getSubmittedFileName().isBlank();
        if (namedPackage && hasFilename) return part;
        if (firstFile == null && hasFilename) firstFile = part;
      }
      if (firstFile != null) return firstFile;
      throw new RepositoryExceptions.BadRequestException(
          "Alpine multipart upload requires an .apk file part");
    } catch (IOException | ServletException error) {
      throw new RepositoryExceptions.BadRequestException("Invalid Alpine multipart upload", error);
    }
  }

  private static ResponseEntity<?> aptUploadResponse(AptService.PublishedPackage published) {
    return ResponseEntity.status(201)
        .header(HttpHeaders.LOCATION, published.path())
        .body(Map.of(
            "path", published.path(),
            "name", published.packageName(),
            "version", published.version(),
            "architecture", published.architecture(),
            "sha256", published.sha256(),
            "size", published.size()));
  }

  private static ResponseEntity<?> alpineUploadResponse(
      AlpineService.PublishedPackage published) {
    return ResponseEntity.status(201)
        .header(HttpHeaders.LOCATION, published.path())
        .body(Map.of(
            "path", published.path(),
            "name", published.packageName(),
            "version", published.version(),
            "architecture", published.architecture(),
            "identity", published.identity(),
            "sha256", published.sha256(),
            "size", published.size()));
  }

  private static String firstNonBlank(String first, String second) {
    if (first != null && !first.isBlank()) return first;
    return second == null || second.isBlank() ? null : second;
  }
}
