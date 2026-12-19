package com.github.klboke.kkrepo.server.routing.terraform;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPath;
import com.github.klboke.kkrepo.protocol.terraform.TerraformPathParser;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import com.github.klboke.kkrepo.server.runtime.RepositoryExceptions;
import com.github.klboke.kkrepo.server.runtime.RepositoryRequestAttributes;
import com.github.klboke.kkrepo.server.runtime.RepositoryResponse;
import com.github.klboke.kkrepo.server.runtime.security.ClientAddress;
import com.github.klboke.kkrepo.server.terraform.TerraformService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class TerraformProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.TERRAFORM, 0);

  private final TerraformPathParser parser = new TerraformPathParser();
  private final TerraformService terraform;
  private final RepositoryRouteSupport http;

  public TerraformProtocolHandler(
      TerraformService terraform,
      RepositoryRouteSupport http) {
    this.terraform = terraform;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    var runtime = context.runtime();
    var request = context.servletRequest();
    return switch (context.method().name()) {
      case "GET", "HEAD" -> {
        boolean headOnly = HttpMethod.HEAD.equals(context.method());
        RepositoryResponse response = terraform.get(runtime, path(context),
            http.repositoryBaseUrl(request, runtime.name()), tokenSegment(request), headOnly);
        yield headOnly ? http.toHeadResponse(response, request) : http.toStreamingResponse(response, request);
      }
      case "PUT" -> {
        TerraformPath path = path(context);
        RepositoryResponse response;
        try (InputStream body = request.getInputStream()) {
          response = terraform.put(runtime, path, body, context.contentType(),
              request.getHeader(HttpHeaders.CONTENT_DISPOSITION),
              request.getHeader(TerraformService.PROVIDER_PROTOCOLS_HEADER),
              http.requestUserId(request), ClientAddress.from(request));
        }
        yield ResponseEntity.status(response.status()).build();
      }
      case "DELETE" -> throw new RepositoryExceptions.MethodNotAllowed(
          "Terraform client repository paths do not support DELETE");
      default -> throw new RepositoryExceptions.MethodNotAllowed(
          context.method() + " is not supported for " + runtime.format() + " repositories");
    };
  }

  private TerraformPath path(RepositoryProtocolRequest context) {
    return parser.parse(http.extractRepositoryPath(context.repositoryName(), context.servletRequest(), true));
  }

  private static String tokenSegment(HttpServletRequest request) {
    Object value = request.getAttribute(RepositoryRequestAttributes.TERRAFORM_URL_TOKEN_SEGMENT);
    return value instanceof String token && !token.isBlank() ? token : null;
  }
}
