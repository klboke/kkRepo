package com.github.klboke.kkrepo.server.routing.pub;

import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.pub.PubPath;
import com.github.klboke.kkrepo.protocol.pub.PubPathParser;
import com.github.klboke.kkrepo.server.pub.PubExceptions;
import com.github.klboke.kkrepo.server.pub.PubGroupService;
import com.github.klboke.kkrepo.server.pub.PubHostedService;
import com.github.klboke.kkrepo.server.pub.PubProxyService;
import com.github.klboke.kkrepo.server.pub.PubStagingService;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.staging.StagingSelector;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class PubProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.PUB, 0);

  private final PubPathParser parser = new PubPathParser();
  private final PubHostedService hosted;
  private final PubProxyService proxy;
  private final PubGroupService group;
  private final RepositoryRouteSupport http;
  private PubStagingService pubStaging;

  @org.springframework.beans.factory.annotation.Autowired(required = false)
  public void setPubStagingService(PubStagingService pubStaging) {
    this.pubStaging = pubStaging;
  }

  public PubProtocolHandler(
      PubHostedService hosted, PubProxyService proxy, PubGroupService group,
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
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) {
    var runtime = context.runtime();
    var request = context.servletRequest();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        PubPath path = parser.parse(http.extractRepositoryPath(context.repositoryName(), request, true));
        RepositoryResponse resp = read(runtime, path, request, headOnly);
        yield headOnly ? http.toHeadResponse(resp, request) : http.toStreamingResponse(resp, request);
      }
      case "POST" -> upload(runtime, context.repositoryName(), request);
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private ResponseEntity<?> upload(RepositoryRuntime runtime, String name, HttpServletRequest request) {
    PubPath path = parser.parse(http.extractRepositoryPath(name, request, true));
    if (!runtime.isHosted()) {
      throw new PubExceptions.PubNotFoundException(path.rawPath());
    }
    if (path.kind() != PubPath.Kind.PUBLISH_UPLOAD) {
      throw new PubExceptions.MethodNotAllowed("Unsupported Pub POST path: " + path.rawPath());
    }
    Part part = pubFilePart(request);
    try {
      return http.toStreamingResponse(hosted.upload(runtime, path.sessionId(), http.multipartFields(request), part,
          http.repositoryBaseUrl(request, runtime.name()), http.requestUserId(request), http.requestApiKeyId(request)));
    } catch (IOException e) {
      throw new PubExceptions.BadRequestException("Failed reading Pub multipart upload", e);
    }
  }

  private static com.github.klboke.kkrepo.auth.PermissionSubject permissionSubject(
      HttpServletRequest request) {
    Object subject = request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    return subject instanceof AuthenticatedSubject authenticated
        ? authenticated.permissionSubject() : null;
  }

  private RepositoryResponse read(
      RepositoryRuntime runtime,
      PubPath path,
      HttpServletRequest request,
      boolean headOnly) {
    String baseUrl = http.repositoryBaseUrl(request, runtime.name());
    return switch (runtime.type()) {
      case HOSTED -> {
        if (path.kind() == PubPath.Kind.PUBLISH_INIT) {
          yield hosted.initPublish(runtime, baseUrl, http.requestUserId(request), http.requestApiKeyId(request), headOnly);
        }
        if (path.kind() == PubPath.Kind.PUBLISH_FINALIZE) {
          String stagingSession = StagingSelector.resolve(request);
          if (stagingSession != null) {
            if (pubStaging == null) {
              throw new org.springframework.web.server.ResponseStatusException(
                  org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE,
                  "Staging is unavailable");
            }
            yield pubStaging.finalizeStaged(
                runtime, path.sessionId(), stagingSession, http.requestUserId(request),
                http.requestApiKeyId(request),
                com.github.klboke.kkrepo.server.runtime.security.ClientAddress.from(request),
                permissionSubject(request), headOnly);
          }
          yield hosted.finalizeUpload(runtime, path.sessionId(), http.requestUserId(request),
              http.requestApiKeyId(request), request.getHeader(HttpHeaders.USER_AGENT), headOnly);
        }
        yield hosted.get(runtime, path, baseUrl, headOnly);
      }
      case PROXY -> proxy.get(runtime, path, baseUrl, headOnly);
      case GROUP -> group.get(runtime, path, baseUrl, headOnly);
    };
  }

  private static Part pubFilePart(HttpServletRequest request) {
    try {
      Part firstFile = null;
      for (Part part : request.getParts()) {
        if (part == null || part.getSize() <= 0) {
          continue;
        }
        boolean namedFile = "file".equals(part.getName());
        boolean hasFilename = part.getSubmittedFileName() != null
            && !part.getSubmittedFileName().isBlank();
        if (namedFile) {
          return part;
        }
        if (firstFile == null && hasFilename) {
          firstFile = part;
        }
      }
      if (firstFile != null) {
        return firstFile;
      }
      throw new PubExceptions.BadRequestException("Pub multipart upload requires a file part");
    } catch (IOException | ServletException e) {
      throw new PubExceptions.BadRequestException("Invalid Pub multipart upload", e);
    }
  }
}
