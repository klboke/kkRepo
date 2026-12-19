package com.github.klboke.kkrepo.server.replication;

import com.github.klboke.kkrepo.core.RepositoryFormat;
import com.github.klboke.kkrepo.core.RepositoryRecipes;
import com.github.klboke.kkrepo.persistence.jdbc.api.RepositoryDao;
import com.github.klboke.kkrepo.server.config.RepositoryUrlPrefix;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UriUtils;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@ConditionalOnProperty(name = "kkrepo.read-only", havingValue = "true")
final class ReadOnlyFilter extends OncePerRequestFilter {
  private static final Pattern PATH = Pattern.compile("^([a-zA-Z0-9._-]+)(?:/(.*))?$");
  private final RepositoryDao repositories;

  ReadOnlyFilter(RepositoryDao repositories) {
    this.repositories = repositories;
  }

  @Override
  protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
      FilterChain chain) throws IOException, ServletException {
    String uri = request.getRequestURI().substring(request.getContextPath().length());
    String method = request.getMethod();
    boolean read = "GET".equals(method) || "HEAD".equals(method);
    if (!allowed(uri, RepositoryUrlPrefix.path(request), method)) {
      if (!read) response.setHeader("Allow", "GET, HEAD");
      response.setStatus(read ? 404 : 405);
      return;
    }
    chain.doFilter(request, response);
  }

  boolean allowed(String uri, String prefix, String method) {
    boolean read = "GET".equals(method) || "HEAD".equals(method);
    if (uri.equals("/internal/replication")) return read || "PUT".equals(method);
    if (uri.equals("/v2/") || uri.equals("/v2") || uri.equals("/service/rest/v1/docker/token")
        || uri.equals("/actuator/health") || uri.equals("/admin/replication")
        || uri.equals("/admin/assets/replication.js") || uri.equals("/admin/assets/admin.css")
        || uri.equals("/admin/assets/favicon.svg") || uri.equals("/browse/assets/themes/default.css")
        || uri.equals("/admin/assets/replication.css")) {
      return read;
    }
    if (!read && !"POST".equals(method)) return false;
    boolean docker = uri.startsWith("/v2/");
    if (!docker && !uri.startsWith(prefix)) return false;
    var path = PATH.matcher(uri.substring(docker ? 4 : prefix.length()));
    if (!path.matches() || unsafe(uri)) return false;
    return repositories.findByName(path.group(1))
        .filter(repo -> repo.online() && docker == (repo.format() == RepositoryFormat.DOCKER))
        .filter(repo -> RepositoryRecipes.byName(repo.recipeName())
            .filter(recipe -> recipe.type() == repo.type() && recipe.format() == repo.format())
            .isPresent())
        .filter(repo -> read || readPost(repo.format(), path.group(2)))
        .isPresent();
  }

  private static boolean readPost(RepositoryFormat format, String path) {
    if (path == null) return false;
    return switch (format) {
      case GITLFS -> path.equals("info/lfs/objects/batch");
      case SWIFT -> path.equals("login");
      case HUGGINGFACE -> path.startsWith("api/models/") && path.contains("/paths-info/");
      default -> false;
    };
  }

  private static boolean unsafe(String uri) {
    try {
      String decoded = UriUtils.decode(uri, StandardCharsets.UTF_8);
      return decoded.contains("%") || decoded.contains(";") || decoded.contains("//")
          || decoded.contains("\\") || decoded.chars().anyMatch(Character::isISOControl)
          || (decoded + "/").contains("/../") || (decoded + "/").contains("/./");
    } catch (IllegalArgumentException ex) {
      return true;
    }
  }
}
