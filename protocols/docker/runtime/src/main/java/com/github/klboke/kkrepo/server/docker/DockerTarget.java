package com.github.klboke.kkrepo.server.docker;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.http.UriPathDecoder;
import com.github.klboke.kkrepo.protocol.docker.DockerErrorCode;
import com.github.klboke.kkrepo.protocol.docker.DockerPath;
import com.github.klboke.kkrepo.protocol.docker.DockerPathParser;
import com.github.klboke.kkrepo.protocol.docker.DockerProtocolException;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import jakarta.servlet.http.HttpServletRequest;

/**
 * The registry route shared by authorization and dispatch. {@code repository} is the name used by
 * the client, possibly a former one: it only builds challenges and links. Permissions and token
 * scopes use the current name of {@code runtime}.
 */
record DockerTarget(String repository, DockerPath path, boolean connectorRoute, RepositoryRuntime runtime) {
  private static final String AUTHORIZED_TARGET = DockerTarget.class.getName() + ".authorized";
  private static final DockerPathParser PARSER = new DockerPathParser();

  // Keep the authorized path and immutable runtime together for this request only. A concurrent
  // catalog refresh must not cause MVC to resolve a different repository after authorization.
  void bind(HttpServletRequest request) {
    request.setAttribute(AUTHORIZED_TARGET, this);
  }

  static DockerTarget forDispatch(HttpServletRequest request) {
    if (request.getAttribute(AUTHORIZED_TARGET) instanceof DockerTarget target) {
      return target;
    }
    // Never reconstruct a repository route that did not pass the registry filter.
    throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "Docker repository route is missing");
  }

  static DockerTarget resolve(HttpServletRequest request, RepositoryRuntimeRegistry registry) {
    String uri = requestPath(request);
    if (uri.equals("/v2") || uri.equals("/v2/")) {
      return new DockerTarget(null, PARSER.parse(""), false, null);
    }
    if (!uri.startsWith("/v2/")) {
      return null;
    }
    String raw = uri.substring("/v2/".length());
    Object connector = request.getAttribute(DockerConnectorConfiguration.CONNECTOR_REPOSITORY_ATTRIBUTE);
    if (connector instanceof String mapped && !mapped.isBlank()) {
      return resolve(mapped, PARSER.parse(raw), true, registry);
    }
    int slash = raw.indexOf('/');
    if (slash <= 0) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "Docker repository route is missing");
    }
    // Split the raw path first so escaped separators cannot change the repository boundary.
    String repository;
    try {
      repository = UriPathDecoder.decodeSegment(raw.substring(0, slash));
    } catch (IllegalArgumentException e) {
      throw new DockerProtocolException(DockerErrorCode.NAME_INVALID, "Invalid repository URI path", 400);
    }
    return resolve(repository, PARSER.parse(raw.substring(slash + 1)), false, registry);
  }

  private static DockerTarget resolve(
      String repository, DockerPath path, boolean connectorRoute, RepositoryRuntimeRegistry registry) {
    if (path.kind() == DockerPath.Kind.BASE) {
      return new DockerTarget(repository, path, connectorRoute, null);
    }
    if (repository.isBlank()) {
      throw new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, "Docker repository route is missing");
    }
    RepositoryRuntime runtime = registry.resolve(repository)
        .filter(entry -> entry.format() == RepositoryFormat.DOCKER)
        .orElseThrow(() -> new DockerProtocolException(DockerErrorCode.NAME_UNKNOWN, repository));
    return new DockerTarget(repository, path, connectorRoute, runtime);
  }

  static String requestPath(HttpServletRequest request) {
    String uri = request.getRequestURI();
    String contextPath = request.getContextPath();
    if (contextPath != null && !contextPath.isBlank() && uri.startsWith(contextPath)) {
      return uri.substring(contextPath.length());
    }
    return uri;
  }
}
