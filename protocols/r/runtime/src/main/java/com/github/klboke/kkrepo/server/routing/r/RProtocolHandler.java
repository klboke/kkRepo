package com.github.klboke.kkrepo.server.routing.r;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.server.r.RService;
import com.github.klboke.kkrepo.server.routing.LegacyRepositoryProtocolHandler;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRequest;
import com.github.klboke.kkrepo.server.routing.RepositoryProtocolRoute;
import com.github.klboke.kkrepo.server.routing.RepositoryRouteSupport;
import java.io.IOException;
import java.util.Collection;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

@Component
public final class RProtocolHandler implements LegacyRepositoryProtocolHandler {
  private static final List<RepositoryProtocolRoute> ROUTES =
      RepositoryProtocolRoute.forFormat(RepositoryFormat.R, 0);

  private final RService r;
  private final RepositoryRouteSupport http;

  public RProtocolHandler(RService r, RepositoryRouteSupport http) {
    this.r = r;
    this.http = http;
  }

  @Override
  public Collection<RepositoryProtocolRoute> routes() {
    return ROUTES;
  }

  @Override
  public ResponseEntity<?> handle(RepositoryProtocolRequest context) throws IOException {
    return http.packageContent(context, this::r, ".tar.gz", "r");
  }

  private RService r() {
    if (r == null) {
      throw new IllegalStateException("R repository service is unavailable");
    }
    return r;
  }
}
