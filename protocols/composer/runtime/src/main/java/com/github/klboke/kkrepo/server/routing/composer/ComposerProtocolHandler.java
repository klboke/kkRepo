package com.github.klboke.kkrepo.server.routing.composer;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.composer.ComposerPath;
import com.github.klboke.kkrepo.protocol.composer.ComposerPathParser;
import com.github.klboke.kkrepo.server.composer.ComposerGroupService;
import com.github.klboke.kkrepo.server.composer.ComposerHostedService;
import com.github.klboke.kkrepo.server.composer.ComposerProxyService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class ComposerProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.COMPOSER, 0);

  private final ComposerPathParser parser = new ComposerPathParser();
  private final ComposerHostedService hosted;
  private final ComposerProxyService proxy;
  private final ComposerGroupService group;
  private final RepositoryRouteSupport http;

  public ComposerProtocolHandler(
      ComposerHostedService hosted, ComposerProxyService proxy,
      ComposerGroupService group, RepositoryRouteSupport http) {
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
    if (!HttpMethod.GET.equals(context.method()) && !HttpMethod.HEAD.equals(context.method())) {
      throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    }
    boolean headOnly = HttpMethod.HEAD.equals(context.method());
    String raw = http.extractRepositoryPath(context.repositoryName(), request, true);
    ComposerPath path = request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH) instanceof String
        ? parser.parseCanonical(raw) : parser.parse(raw);
    RepositoryResponse response = read(runtime, path, request, headOnly);
    return headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
  }

  private RepositoryResponse read(
      RepositoryRuntime runtime,
      ComposerPath path,
      HttpServletRequest request,
      boolean headOnly) {
    String baseUrl = http.repositoryBaseUrl(request, runtime.name());
    String filter = request.getParameter("filter");
    return switch (runtime.type()) {
      case HOSTED -> hosted.get(runtime, path, baseUrl, filter, headOnly);
      case PROXY -> proxy.get(runtime, path, baseUrl, filter, headOnly);
      case GROUP -> group.get(runtime, path, baseUrl, filter, headOnly);
    };
  }
}
