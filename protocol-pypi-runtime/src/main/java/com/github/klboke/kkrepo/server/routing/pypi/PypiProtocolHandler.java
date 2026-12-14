package com.github.klboke.kkrepo.server.routing.pypi;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.pypi.PypiExceptions;
import com.github.klboke.kkrepo.protocol.pypi.PypiRequestPath;
import com.github.klboke.kkrepo.server.pypi.PypiGroupService;
import com.github.klboke.kkrepo.server.pypi.PypiHostedService;
import com.github.klboke.kkrepo.server.pypi.PypiPartialFetchSupport;
import com.github.klboke.kkrepo.server.pypi.PypiProxyService;
import com.github.klboke.kkrepo.server.pypi.PypiResponse;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryDirectoryListing;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.RepositoryRuntime;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.multipart.MultipartFile;

/** Package downloads, directory listings and legacy uploads. The simple index has its own controller. */
@Component
public final class PypiProtocolHandler implements RepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.PYPI, 0);

  private final PypiHostedService hosted;
  private final PypiProxyService proxy;
  private final PypiGroupService group;
  private final RepositoryDirectoryListing listing;
  private final RepositoryRouteSupport http;
  private final PypiPartialFetchSupport ranges = new PypiPartialFetchSupport();

  public PypiProtocolHandler(PypiHostedService hosted, PypiProxyService proxy, PypiGroupService group,
      RepositoryDirectoryListing listing, RepositoryRouteSupport http) {
    this.hosted = hosted;
    this.proxy = proxy;
    this.group = group;
    this.listing = listing;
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
      case "GET", "HEAD" -> read(runtime, context.repositoryName(), request, HttpMethod.HEAD.equals(context.method()));
      case "POST" -> upload(runtime, context.repositoryName(), request);
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private ResponseEntity<?> read(RepositoryRuntime runtime, String name,
      HttpServletRequest request, boolean headOnly) {
    String raw = http.extractRepositoryPath(name, request, true);
    String path = request.getAttribute(RepositoryRequestAttributes.NORMALIZED_REPOSITORY_PATH) instanceof String
        ? raw : PypiRequestPath.decode(raw);
    boolean directory = path.endsWith("/");
    PypiResponse response = directory
        ? directoryListing(runtime.name(), path, headOnly)
        : getPackage(runtime, path, headOnly);
    if (!headOnly && !directory) {
      response = ranges.apply(request, response);
    }
    return headOnly ? http.toHeadResponse(adapt(response), request)
        : http.toStreamingResponse(adapt(response), request);
  }

  private ResponseEntity<Void> upload(RepositoryRuntime runtime, String name, HttpServletRequest request) {
    if (!runtime.isHosted()) {
      throw new PypiExceptions.MethodNotAllowed(
          "PyPI uploads are only valid on hosted repositories");
    }
    String raw = http.extractRepositoryPath(name, request, true);
    if (!raw.isBlank()) {
      throw new PypiExceptions.MethodNotAllowed(
          "PyPI multipart upload is only valid at repository root");
    }
    if (!http.isMultipart(request.getContentType())
        || !http.hasMultipartBoundary(request.getContentType())) {
      throw new PypiExceptions.BadRequestException(
          "PyPI upload requires multipart/form-data with a boundary");
    }
    Map<String, String> fields = flattenParameters(request.getParameterMap());
    MultipartFile content = multipartFile(request, "content", true);
    MultipartFile signature = multipartFile(request, "gpg_signature", false);
    try {
      PypiResponse response = hosted.upload(
          runtime,
          fields,
          content,
          signature,
          http.requestUserId(request),
          ClientAddress.from(request));
      return ResponseEntity.status(response.status()).build();
    } catch (IOException error) {
      throw new PypiExceptions.BadRequestException(
          "Unable to read PyPI multipart upload: " + error.getMessage());
    }
  }

  private PypiResponse getPackage(RepositoryRuntime runtime, String path, boolean headOnly) {
    return switch (runtime.type()) {
      case HOSTED -> hosted.getPackage(runtime, path, headOnly);
      case PROXY -> proxy.getPackage(runtime, path, headOnly);
      case GROUP -> group.getPackage(runtime, path, headOnly);
    };
  }

  private PypiResponse directoryListing(String repository, String path, boolean headOnly) {
    String listingPath = trimTrailingSlashes(path);
    String html = listing.render(repository, listingPath)
        .orElseThrow(() -> new PypiExceptions.PypiNotFoundException(path));
    byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
    if (headOnly) {
      return PypiResponse.noBody(200, bytes.length, MediaType.TEXT_HTML_VALUE, null, null);
    }
    return PypiResponse.ok(new ByteArrayInputStream(bytes), bytes.length,
        MediaType.TEXT_HTML_VALUE, null, null);
  }

  private RepositoryResponse adapt(PypiResponse response) {
    RepositoryResponse converted = response.hasBody()
        ? RepositoryResponse.ok(response::body, response.contentLength(), response.contentType(),
            response.etag(), response.lastModified())
        : RepositoryResponse.noBody(response.status(), response.contentLength(), response.contentType(),
            response.etag(), response.lastModified());
    response.headers().forEach(converted::withHeader);
    return converted.withStatus(response.status());
  }

  private static String trimTrailingSlashes(String path) {
    String result = path == null ? "" : path;
    while (result.endsWith("/")) {
      result = result.substring(0, result.length() - 1);
    }
    return result;
  }

  private static Map<String, String> flattenParameters(Map<String, String[]> values) {
    Map<String, String> result = new java.util.LinkedHashMap<>();
    values.forEach((key, list) -> {
      if (list == null || list.length == 0) return;
      result.put(key, String.join("\n", list));
    });
    return result;
  }

  private static MultipartFile multipartFile(
      HttpServletRequest request, String name, boolean required) {
    try {
      for (Part part : request.getParts()) {
        if (name.equals(part.getName())) return new PartMultipartFile(part);
      }
    } catch (IOException | ServletException error) {
      throw new PypiExceptions.BadRequestException(
          "Invalid PyPI multipart upload: " + error.getMessage());
    }
    if (required) {
      throw new PypiExceptions.BadRequestException(
          "PyPI upload requires multipart file field '" + name + "'");
    }
    return null;
  }

  private record PartMultipartFile(Part part) implements MultipartFile {
    @Override
    public String getName() {
      return part.getName();
    }

    @Override
    public String getOriginalFilename() {
      return part.getSubmittedFileName();
    }

    @Override
    public String getContentType() {
      return part.getContentType();
    }

    @Override
    public boolean isEmpty() {
      return part.getSize() == 0;
    }

    @Override
    public long getSize() {
      return part.getSize();
    }

    @Override
    public byte[] getBytes() throws IOException {
      try (InputStream input = part.getInputStream()) {
        return input.readAllBytes();
      }
    }

    @Override
    public InputStream getInputStream() throws IOException {
      return part.getInputStream();
    }

    @Override
    public void transferTo(File destination) throws IOException {
      try (InputStream input = part.getInputStream()) {
        Files.copy(input, destination.toPath(), StandardCopyOption.REPLACE_EXISTING);
      }
    }
  }
}
