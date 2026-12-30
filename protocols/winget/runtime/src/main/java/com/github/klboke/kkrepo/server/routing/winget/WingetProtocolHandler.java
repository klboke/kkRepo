package com.github.klboke.kkrepo.server.routing.winget;

import static com.github.klboke.kkrepo.protocol.winget.WingetProtocol.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.winget.WingetManifest;
import com.github.klboke.kkrepo.protocol.winget.WingetInstaller;
import com.github.klboke.kkrepo.protocol.winget.WingetResource;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.security.AuthenticatedSubject;
import com.github.klboke.kkrepo.server.winget.WingetHostedService;
import com.github.klboke.kkrepo.server.winget.WingetService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@Component
public class WingetProtocolHandler implements RepositoryProtocolHandler {
  private final WingetService service;
  private final WingetHostedService hosted;

  private final com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport http;

  public WingetProtocolHandler(WingetService service, WingetHostedService hosted,
      com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport http) {
    this.http = http;
    this.service = service;
    this.hosted = hosted;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return RepositoryProtocolRoute.forFormat(RepositoryFormat.WINGET, 0);
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    try {
      return dispatch(context);
    } catch (Failure error) {
      return json(context.method(), error.status, array().add(object()
          .put("ErrorCode", error.status).put("ErrorMessage", error.getMessage())));
    }
  }

  private ResponseEntity<?> dispatch(RepositoryProtocolRequest context) throws IOException {
    var request = context.servletRequest();
    var method = context.method();
    var path = context.path();
    var repo = context.runtime();
    if (!repo.online()) throw new Failure(503, "Repository offline");
    var contracts = Collections.list(request.getHeaders("Version"));
    require(contracts.isEmpty() || contracts.contains(VERSION), "Version header");
    var tokens = Collections.list(request.getHeaders("ContinuationToken"));
    require(tokens.isEmpty() || (tokens.size() == 1 && "manifestSearch".equals(path)), "ContinuationToken");
    if ("information".equals(path)) {
      if (method != HttpMethod.GET) return unsupported("GET");
      parameters(request, Set.of());
      return json(method, 200, service.info(repo));
    }
    var subject = (AuthenticatedSubject) request.getAttribute(AuthenticatedSubject.REQUEST_ATTRIBUTE);
    if (subject == null) throw new Failure(401, "Authentication required");
    if ("manifestSearch".equals(path)) {
      if (method != HttpMethod.POST) return unsupported("POST");
      parameters(request, Set.of());
      return json(method, 200, service.page(repo, subject, body(request, SEARCH_BYTES),
          request.getHeader("ContinuationToken")));
    }
    if (!path.startsWith("packages/") && !path.startsWith("packageManifests/")
        && (path.endsWith(".json") || WingetInstaller.filename(path.substring(path.lastIndexOf('/') + 1)))) {
      if (method != HttpMethod.GET && method != HttpMethod.HEAD) return unsupported("GET, HEAD");
      parameters(request, Set.of("sha256"));
      var file = service.file(repo, subject, path, method == HttpMethod.HEAD, request.getParameter("sha256"));
      return method == HttpMethod.HEAD ? http.toHeadResponse(file, request)
          : http.toStreamingResponse(file, request);
    }
    var resource = WingetResource.parse(path);
    String allow = resource.allowed(repo.isHosted());
    if (!List.of(allow.split(", ")).contains(method.name())) return unsupported(allow);
    if (method == HttpMethod.GET) {
      if (resource.kind() == WingetResource.Kind.MANIFEST) {
        parameters(request, Set.of("Version", "Market"));
        String version = request.getParameter("Version");
        String market = request.getParameter("Market");
        if (version != null) WingetManifest.version(version);
        if (market != null) WingetManifest.market(market);
        return json(method, 200, service.manifest(repo, subject, resource.id(), version, market,
            http.repositoryBaseUrl(request, repo.name())));
      }
      parameters(request, resource.collection() ? Set.of("ContinuationToken") : Set.of());
      return json(method, 200, service.read(repo, subject, path, resource, request.getParameter("ContinuationToken")));
    }
    parameters(request, Set.of());
    ObjectNode input = method == HttpMethod.DELETE ? null : body(request, MAX_BYTES);
    hosted.write(repo, resource, path, input, subject, request.getRemoteAddr());
    return json(method, 201, input == null ? null : envelope(input));
  }

  private static void parameters(HttpServletRequest request, Set<String> allowed) {
    request.getParameterMap().forEach((name, values) ->
        require(allowed.contains(name) && values.length == 1, "query parameter"));
  }

  private static ObjectNode body(HttpServletRequest request, int limit) throws IOException {
    String type = request.getContentType();
    if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].trim())) {
      throw new Failure(415, "Expected application/json");
    }
    if (request.getContentLengthLong() > limit) throw new Failure(413, "Request too large");
    byte[] data = request.getInputStream().readNBytes(limit + 1);
    if (data.length > limit) throw new Failure(413, "Request too large");
    return parse(data);
  }

  private static ResponseEntity<?> unsupported(String allow) {
    return ResponseEntity.status(405).header(HttpHeaders.ALLOW, allow).build();
  }

  private static ResponseEntity<?> json(HttpMethod method, int status, JsonNode value) {
    if (value == null) return ResponseEntity.noContent().build();
    byte[] body = bytes(value);
    if (body.length > MAX_BYTES) throw new Failure(503, "Result too large");
    var response = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
        .header(HttpHeaders.CACHE_CONTROL, "no-store").contentLength(body.length);
    if (method == HttpMethod.HEAD) return response.build();
    if (method == HttpMethod.GET) return response.body((StreamingResponseBody) out -> out.write(body));
    return response.body(body);
  }
}
