package com.github.klboke.kkrepo.server.routing.pypi;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.protocol.pypi.PypiPaths;
import com.github.klboke.kkrepo.server.pypi.PypiGroupService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryPathPolicy;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntimeRegistry;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

@RestController
@RequestMapping("${kkrepo.compatibility.repository-url-prefix:/repository}/{name}")
public class PypiRepositoryController {
  private final RepositoryPathPolicy routingPolicy;
  private final RepositoryRouteSupport http;
  private final RepositoryRuntimeRegistry registry;
  private final PypiHostedService hosted;
  private final PypiProxyService proxy;
  private final PypiGroupService group;

  public PypiRepositoryController(
      RepositoryRuntimeRegistry registry,
      PypiHostedService hosted,
      PypiProxyService proxy,
      PypiGroupService group,
      RepositoryPathPolicy routingPolicy,
      RepositoryRouteSupport http) {
    this.routingPolicy = routingPolicy;
    this.http = http;
    this.registry = registry;
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
  }

  @GetMapping({"/simple", "/simple/"})
  public ResponseEntity<StreamingResponseBody> getRootIndex(
      @PathVariable("name") String name,
      HttpServletRequest request) {
    return http.toStreamingResponse(dispatchRoot(resolve(name, PypiPaths.INDEX_PREFIX, request), false), request);
  }

  @RequestMapping(value = {"/simple", "/simple/"}, method = RequestMethod.HEAD)
  public ResponseEntity<Void> headRootIndex(
      @PathVariable("name") String name,
      HttpServletRequest request) {
    return http.toHeadResponse(dispatchRoot(resolve(name, PypiPaths.INDEX_PREFIX, request), true), request);
  }

  @GetMapping({"/simple/{project}", "/simple/{project}/"})
  public ResponseEntity<StreamingResponseBody> getIndex(
      @PathVariable("name") String name,
      @PathVariable("project") String project,
      HttpServletRequest request) {
    return http.toStreamingResponse(dispatchIndex(resolve(name, PypiPaths.indexPath(project), request), project, false), request);
  }

  @RequestMapping(value = {"/simple/{project}", "/simple/{project}/"}, method = RequestMethod.HEAD)
  public ResponseEntity<Void> headIndex(
      @PathVariable("name") String name,
      @PathVariable("project") String project,
      HttpServletRequest request) {
    return http.toHeadResponse(dispatchIndex(resolve(name, PypiPaths.indexPath(project), request), project, true), request);
  }

  private RepositoryResponse dispatchRoot(RepositoryRuntime runtime, boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.getRootIndex(runtime, headOnly);
      case PROXY -> proxy.getRootIndex(runtime, headOnly);
      case GROUP -> group.getRootIndex(runtime, headOnly);
    };
  }

  private RepositoryResponse dispatchIndex(RepositoryRuntime runtime, String project, boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.getIndex(runtime, project, headOnly);
      case PROXY -> proxy.getIndex(runtime, project, headOnly);
      case GROUP -> group.getIndex(runtime, project, headOnly);
    };
  }

  private RepositoryRuntime resolve(String name, String path, HttpServletRequest request) {
    RepositoryRuntime runtime = resolve(name);
    return routingPolicy.prepareCanonical(runtime, path, request);
  }

  private RepositoryRuntime resolve(String name) {
    RepositoryRuntime runtime = registry.resolve(name)
        .orElseThrow(() -> new PypiExceptions.PypiNotFoundException("Repository not found: " + name));
    if (runtime.format() != RepositoryFormat.PYPI) {
      throw new PypiExceptions.PypiNotFoundException("Repository is not PyPI format: " + name);
    }
    return runtime;
  }
}
